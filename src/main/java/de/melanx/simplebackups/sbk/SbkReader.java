package de.melanx.simplebackups.sbk;

import de.melanx.simplebackups.SimpleBackups;

import java.io.*;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/**
 * Reads and extracts SBK archives.
 *
 * <p>{@link #info} loads only the header and index - no frame data is decompressed -
 * making it suitable for displaying backup details.
 *
 * <p>{@link #extractAll} decompresses all frames and reconstructs every file,
 * restoring original file formats and last-modified timestamps.
 */
public final class SbkReader {

    // header-declared blocks (frame directory, index) are read into one array each
    private static final long MAX_BLOCK_SIZE = 256L * 1024 * 1024;

    private SbkReader() {}

    /**
     * Returns archive metadata and the full file index without decompressing frame data.
     *
     * @param archivePath path to the {@code .sbk} file
     * @throws SbkException if the header or index checksum is invalid
     */
    public static SbkInfo info(Path archivePath) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(archivePath.toFile(), "r")) {
            Contents contents = SbkReader.open(raf);
            SbkHeader header = contents.header();
            SbkFrameDir frameDir = contents.frameDir();
            List<SbkIndexEntry> entries = contents.entries();

            int[] groupFrames = new int[SbkGroup.values().length];
            long[] groupSizes = new long[SbkGroup.values().length];
            for (SbkGroup g : SbkGroup.values()) {
                List<SbkFrameEntry> gFrames = frameDir.framesFor(g);
                groupFrames[g.id] = gFrames.size();
                long total = 0;
                for (SbkFrameEntry fe : gFrames) total += fe.compressedSize();
                groupSizes[g.id] = total;
            }

            return new SbkInfo(header.formatVersion, header.fileCount, header.frameSizeBytes,
                    groupFrames, groupSizes, entries);
        }
    }

    private record Contents(SbkHeader header, SbkFrameDir frameDir, List<SbkIndexEntry> entries) {}

    /**
     * Reads header, frame directory and index, and checks that they describe an archive that can be restored
     * completely, before any file is written. Checksums only catch accidental damage; every size, offset and count is
     * checked against the file and each other here, so a damaged or crafted archive fails with an
     * {@link SbkException} instead of a runtime error, a huge allocation or a partly restored world.
     */
    private static Contents open(RandomAccessFile raf) throws IOException {
        SbkHeader header = SbkHeader.read(raf);
        long fileLength = raf.length();

        SbkReader.checkRange("Frame directory", header.frameDirOffset, header.frameDirSize, fileLength);
        SbkReader.checkRange("Index", header.indexOffset, header.indexCompressedSize, fileLength);

        raf.seek(header.frameDirOffset);
        byte[] frameDirBytes = new byte[(int) header.frameDirSize];
        raf.readFully(frameDirBytes);
        SbkFrameDir frameDir = SbkFrameDir.read(new DataInputStream(new ByteArrayInputStream(frameDirBytes)), header.frameSizeBytes, fileLength);
        if (frameDir.diskSize() != header.frameDirSize) {
            throw new SbkException("Header declares a frame directory size of " + header.frameDirSize
                    + " bytes, but the frame directory occupies " + frameDir.diskSize() + " bytes");
        }

        raf.seek(header.indexOffset);
        byte[] indexBytes = new byte[(int) header.indexCompressedSize];
        raf.readFully(indexBytes);
        List<SbkIndexEntry> entries = SbkIndex.read(
                new ByteArrayInputStream(indexBytes),
                header.algorithm,
                header.indexCompressedSize,
                header.indexRawSize,
                header.indexChecksum,
                header.formatVersion);
        if (header.fileCount != entries.size()) {
            throw new SbkException("Header declares " + Long.toUnsignedString(header.fileCount)
                    + " files, but the index lists " + entries.size());
        }

        SbkReader.checkStreamRanges(entries, frameDir, header.frameSizeBytes);
        SbkReader.checkPathConflicts(entries);
        return new Contents(header, frameDir, entries);
    }

    /**
     * A block must lie after the header and inside the file. The size is also bounded by the array it is read into.
     */
    private static void checkRange(String what, long offset, long size, long fileLength) {
        // unsigned on disk, so negative values are huge ones; compared without adding to avoid overflow
        if (offset < SbkHeader.DISK_SIZE || size < 0 || offset > fileLength || size > fileLength - offset) {
            throw new SbkException(what + " lies outside of the archive (offset " + Long.toUnsignedString(offset)
                    + ", size " + Long.toUnsignedString(size) + ", file length " + fileLength + ")");
        }

        if (size > MAX_BLOCK_SIZE) {
            throw new SbkException(what + " size " + size + " exceeds sanity limit " + MAX_BLOCK_SIZE);
        }
    }

    /**
     * Every entry must lie within the data of its group. Frames are located by dividing by the frame size, so every
     * frame of a group except the last must be full; the writer never produces anything else.
     */
    private static void checkStreamRanges(List<SbkIndexEntry> entries, SbkFrameDir frameDir, long frameSize) {
        long[] groupSpan = new long[SbkGroup.values().length];
        for (SbkGroup group : SbkGroup.values()) {
            List<SbkFrameEntry> frames = frameDir.framesFor(group);
            for (int i = 0; i < frames.size(); i++) {
                if (i < frames.size() - 1 && frames.get(i).rawSize() != frameSize) {
                    throw new SbkException("Frame " + i + " of group " + group + " is not the last one, but holds only "
                            + frames.get(i).rawSize() + " of " + frameSize + " bytes");
                }

                groupSpan[group.id] += frames.get(i).rawSize();
            }
        }

        for (SbkIndexEntry entry : entries) {
            // unsigned on disk, so negative values are huge ones
            if (entry.streamOffset() < 0 || entry.streamRawSize() < 0 || entry.originalSize() < 0
                    || entry.streamRawSize() > groupSpan[entry.group().id] - entry.streamOffset()) {
                throw new SbkException("Index entry " + entry.path() + " lies outside of the data of group " + entry.group()
                        + " (offset " + Long.toUnsignedString(entry.streamOffset()) + ", size " + Long.toUnsignedString(entry.streamRawSize())
                        + ", group size " + groupSpan[entry.group().id] + ")");
            }
        }
    }

    /**
     * Two entries for the same file, or a file that is also another entry's directory, cannot be restored to one
     * consistent tree; refused before anything is written. Empty and {@code .} components are ignored, as the file
     * system does.
     */
    private static void checkPathConflicts(List<SbkIndexEntry> entries) {
        Map<String, String> files = new HashMap<>();
        for (SbkIndexEntry entry : entries) {
            String key = SbkReader.normalizedPath(entry.path());
            if (key.isEmpty()) {
                throw new SbkException("Archive path '" + entry.path() + "' names the output directory itself");
            }

            String other = files.putIfAbsent(key, entry.path());
            if (other != null) {
                String message = other.equals(entry.path())
                        ? "Archive lists the path '" + entry.path() + "' more than once"
                        : "Archive paths '" + other + "' and '" + entry.path() + "' refer to the same file";
                if (entry.path().indexOf('\uFFFD') >= 0) {
                    // older writers replaced what Java could not decode instead of skipping the file
                    message += ". The path contains U+FFFD: the writer could not decode the original file names, such"
                            + " as names that are not UTF-8, or any non-ASCII name when Java runs in the C or POSIX"
                            + " locale, and stored different files under the same name";
                }

                throw new SbkException(message);
            }
        }

        for (Map.Entry<String, String> file : files.entrySet()) {
            String key = file.getKey();
            for (int slash = key.indexOf('/'); slash >= 0; slash = key.indexOf('/', slash + 1)) {
                String parent = files.get(key.substring(0, slash));
                if (parent != null) {
                    throw new SbkException("Archive path '" + parent + "' is both a file and a directory (it contains '" + file.getValue() + "')");
                }
            }
        }
    }

    private static String normalizedPath(String path) {
        Deque<String> components = new ArrayDeque<>();
        for (String component : path.split("/")) {
            if (component.isEmpty() || component.equals(".")) {
                continue;
            }

            if (component.equals("..") && !components.isEmpty() && !components.peekLast().equals("..")) {
                components.removeLast();
            } else {
                components.addLast(component);
            }
        }

        return String.join("/", components);
    }

    /**
     * Paths that differ only in letter case are different files on Linux, but the same one on Windows and usually
     * macOS, where the later one would silently replace the earlier.
     */
    private static void warnAboutCaseCollisions(List<SbkIndexEntry> entries, Set<String> toExtract) {
        Map<String, String> folded = new HashMap<>();
        int warned = 0;
        for (SbkIndexEntry entry : entries) {
            if (!toExtract.contains(entry.path())) {
                continue;
            }

            String key = SbkReader.normalizedPath(entry.path()).toLowerCase(Locale.ROOT);
            String other = folded.putIfAbsent(key, entry.path());
            if (other != null && warned++ < 10) {
                SimpleBackups.LOGGER.warn("[SBK] Archive paths '{}' and '{}' differ only in letter case; on a case-insensitive file system one replaces the other", other, entry.path());
            }
        }
    }

    public static long extract(Path archivePath, Path outputDir, Set<String> toExtract, SbkProgress progress) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(archivePath.toFile(), "r")) {
            Contents contents = SbkReader.open(raf);
            SbkHeader header = contents.header();
            SbkFrameDir frameDir = contents.frameDir();
            List<SbkIndexEntry> entries = contents.entries();

            // Validate every target path before writing anything, so a malicious archive cannot partially extract
            for (SbkIndexEntry entry : entries) {
                if (toExtract.contains(entry.path())) {
                    SbkReader.resolveEntryPath(outputDir, entry.path());
                }
            }
            SbkReader.warnAboutCaseCollisions(entries, toExtract);

            long frameSize = header.frameSizeBytes;
            int total = toExtract.size();

            // In stream order, the frames are needed in ascending order. The index itself may be sorted differently
            // (the Rust tool sorts it by path, mixing groups), so sort the requested entries instead of relying on it.
            List<SbkIndexEntry> ordered = new ArrayList<>();
            for (SbkIndexEntry entry : entries) {
                if (toExtract.contains(entry.path())) {
                    ordered.add(entry);
                }
            }
            ordered.sort(Comparator.comparingInt((SbkIndexEntry e) -> e.group().id).thenComparingLong(SbkIndexEntry::streamOffset));

            // Frame cache: frameKey → decompressed frame bytes
            Map<Long, byte[]> frameCache = new HashMap<>();
            int extracted = 0;
            for (SbkIndexEntry entry : ordered) {
                // frames before this entry's first one are not needed by it or any later entry; frame keys sort like
                // (group, frame index), so that is every smaller key
                long firstKey = ((long) entry.group().id << 32) | (entry.streamOffset() / frameSize);
                frameCache.keySet().removeIf(key -> key < firstKey);

                Path outFile = SbkReader.resolveEntryPath(outputDir, entry.path());
                Files.createDirectories(outFile.getParent());
                if (entry.group() == SbkGroup.RAW && entry.streamRawSize() > frameSize) {
                    // large unmodified files are written frame by frame instead of being assembled in memory
                    SbkReader.streamRawEntry(raf, header, frameDir, frameCache, entry, outFile);
                } else {
                    for (long key : SbkFrameExtractor.requiredFrames(entry, frameSize)) {
                        if (!frameCache.containsKey(key)) {
                            frameCache.put(key, SbkReader.loadFrame(raf, header, frameDir, key));
                        }
                    }

                    byte[] preprocessed = SbkFrameExtractor.slice(frameCache, entry, frameSize);
                    if (entry.group() != SbkGroup.RAW && header.formatVersion >= 2) {
                        // converted files differ from the original, so check the stored stream instead
                        SbkReader.checkStream(entry, preprocessed);
                    }

                    byte[] fileBytes = SbkReader.postprocess(entry.group(), preprocessed, header.formatVersion);
                    if (entry.group() == SbkGroup.RAW) {
                        SbkReader.checkUnmodified(entry, fileBytes);
                    }

                    Files.write(outFile, fileBytes);
                }

                Files.setLastModifiedTime(outFile, FileTime.fromMillis(entry.mtimeMs()));

                extracted++;
                progress.onFile(extracted, total, entry.path());
            }

            return extracted;
        }
    }

    /**
     * Extracts all files from the archive into {@code outputDir}, preserving directory
     * structure and last-modified timestamps.
     *
     * @param archivePath path to the {@code .sbk} file
     * @param outputDir   destination directory; created if absent
     * @param progress    progress callback
     * @return number of files extracted
     */
    public static long extractAll(Path archivePath, Path outputDir, SbkProgress progress) throws IOException {
        SbkInfo info = SbkReader.info(archivePath);
        Set<String> toExtract = new HashSet<>();
        info.entries().forEach(entry -> toExtract.add(entry.path()));

        return SbkReader.extract(archivePath, outputDir, toExtract, progress);
    }

    /**
     * Resolves an archive entry path against {@code outputDir}.
     *
     * @throws SbkException if the path is empty, absolute, or would end up outside of {@code outputDir}
     */
    static Path resolveEntryPath(Path outputDir, String entryPath) {
        Path base = outputDir.toAbsolutePath().normalize();
        Path resolved;
        try {
            // writers only use '/'; a backslash would be a separator on Windows but part of the name elsewhere
            if (entryPath.isEmpty() || entryPath.indexOf('\\') >= 0 || Path.of(entryPath).isAbsolute() || entryPath.startsWith("/")) {
                throw new SbkException("Illegal path in archive: " + entryPath);
            }

            resolved = base.resolve(entryPath).normalize();
        } catch (InvalidPathException e) {
            throw new SbkException("Illegal path in archive: " + entryPath, e);
        }

        if (!resolved.startsWith(base) || resolved.equals(base)) {
            throw new SbkException("Illegal path in archive: " + entryPath);
        }

        return resolved;
    }

    /**
     * RAW files are stored as they are, so they must match the size and checksum recorded when they were backed up.
     * Files of the other groups are converted when written, so their stream checksum is checked before they are
     * converted back instead ({@link #checkStream}); version 1 archives have none, there only the frame checksums.
     *
     * @throws SbkException if the file differs from what was backed up
     */
    private static void checkUnmodified(SbkIndexEntry entry, byte[] fileBytes) {
        if (fileBytes.length != entry.originalSize() || SbkChecksum.xxHash32(fileBytes) != entry.fileChecksum()) {
            throw new SbkException("Checksum mismatch for " + entry.path());
        }
    }

    /**
     * Reads, verifies and decompresses one frame. Frame key encoding: {@code (groupId << 32) | frameIndex}.
     */
    private static byte[] loadFrame(RandomAccessFile raf, SbkHeader header, SbkFrameDir frameDir, long key) throws IOException {
        int groupId = (int) (key >>> 32);
        long frameIndex = key & 0xFFFFFFFFL;
        SbkGroup group = SbkGroup.fromId(groupId);
        if (group == null) throw new SbkException("Unknown group id: " + groupId);

        List<SbkFrameEntry> gFrames = frameDir.framesFor(group);
        if (frameIndex >= gFrames.size()) {
            throw new SbkException("Frame index " + frameIndex
                    + " out of range for group " + group
                    + " (size=" + gFrames.size() + ")");
        }
        SbkFrameEntry fe = gFrames.get((int) frameIndex);

        raf.seek(fe.frameOffset());
        byte[] compData = new byte[fe.compressedSize()];
        raf.readFully(compData);

        int actualChecksum = SbkChecksum.xxHash32(compData);
        if (actualChecksum != fe.checksum()) {
            throw new SbkException("Frame checksum mismatch for group "
                    + group + " frame " + frameIndex);
        }

        return SbkFrameCompressor.decompress(compData, header.algorithm, fe.rawSize());
    }

    /**
     * Writes a RAW entry frame by frame into a temporary file next to {@code outFile}, so only one frame is in
     * memory at a time. The file is moved into place only when its size and checksum match; otherwise it is deleted
     * and {@code outFile} stays as it was. Frames are not added to the cache: only the first and last one can be
     * shared with another entry, which then decompresses it again.
     */
    private static void streamRawEntry(RandomAccessFile raf, SbkHeader header, SbkFrameDir frameDir, Map<Long, byte[]> frameCache, SbkIndexEntry entry, Path outFile) throws IOException {
        long frameSize = header.frameSizeBytes;
        long entryStart = entry.streamOffset();
        long entryEnd = entryStart + entry.streamRawSize();

        // unique name, so it cannot clash with a file of the archive
        Path part = outFile.resolveSibling(".sbk-" + UUID.randomUUID() + ".part");
        try {
            SbkChecksum.Hasher hasher = new SbkChecksum.Hasher();
            long written = 0;
            try (OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                for (long f = entryStart / frameSize; f <= (entryEnd - 1) / frameSize; f++) {
                    long key = ((long) entry.group().id << 32) | f;
                    byte[] frame = frameCache.get(key);
                    if (frame == null) {
                        frame = SbkReader.loadFrame(raf, header, frameDir, key);
                    }

                    long frameStart = f * frameSize;
                    long readStart = Math.max(entryStart, frameStart);
                    long readEnd = Math.min(entryEnd, frameStart + frame.length);
                    if (readStart >= readEnd) {
                        continue;
                    }

                    int offset = (int) (readStart - frameStart);
                    int length = (int) (readEnd - readStart);
                    hasher.update(frame, offset, length);
                    out.write(frame, offset, length);
                    written += length;
                }
            }

            if (written != entry.streamRawSize()) {
                throw new SbkException("Failed to slice entry " + entry.path() + ": expected "
                        + entry.streamRawSize() + " bytes but got " + written);
            }

            if (written != entry.originalSize() || hasher.digest() != entry.fileChecksum()) {
                throw new SbkException("Checksum mismatch for " + entry.path());
            }

            try {
                Files.move(part, outFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(part, outFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            // a failed cleanup must not hide the reason, e.g. a checksum mismatch
            try {
                Files.deleteIfExists(part);
            } catch (IOException e) {
                t.addSuppressed(e);
            }

            throw t;
        }
    }

    private static void checkStream(SbkIndexEntry entry, byte[] preprocessed) {
        if (SbkChecksum.xxHash32(preprocessed) != entry.streamChecksum()) {
            throw new SbkException("Checksum mismatch for " + entry.path());
        }
    }

    private static byte[] postprocess(SbkGroup group, byte[] preprocessed, int formatVersion) throws IOException {
        return switch(group) {
            case MCA -> McapProcessor.fromMcap(preprocessed, formatVersion);
            case NBT -> SbkReader.wrapGzip(preprocessed);
            case JSON, RAW -> preprocessed;
        };
    }

    private static byte[] wrapGzip(byte[] raw) throws IOException {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(outputStream)) {
            gzip.write(raw);
        }

        return outputStream.toByteArray();
    }
}
