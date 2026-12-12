package de.melanx.simplebackups.sbk;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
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

    private SbkReader() {}

    /**
     * Returns archive metadata and the full file index without decompressing frame data.
     *
     * @param archivePath path to the {@code .sbk} file
     * @throws SbkException if the header or index checksum is invalid
     */
    public static SbkInfo info(Path archivePath) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(archivePath.toFile(), "r")) {
            SbkHeader header = SbkHeader.read(raf);

            raf.seek(header.frameDirOffset);
            byte[] frameDirBytes = new byte[(int) header.frameDirSize];
            raf.readFully(frameDirBytes);
            SbkFrameDir frameDir = SbkFrameDir.read(
                    new DataInputStream(new ByteArrayInputStream(frameDirBytes)));

            raf.seek(header.indexOffset);
            byte[] indexBytes = new byte[(int) header.indexCompressedSize];
            raf.readFully(indexBytes);
            List<SbkIndexEntry> entries = SbkIndex.read(
                    new ByteArrayInputStream(indexBytes),
                    header.algorithm,
                    header.indexCompressedSize,
                    header.indexChecksum,
                    header.formatVersion);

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

    public static long extract(Path archivePath, Path outputDir, Set<String> toExtract, SbkProgress progress) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(archivePath.toFile(), "r")) {
            SbkHeader header = SbkHeader.read(raf);

            raf.seek(header.frameDirOffset);
            byte[] frameDirBytes = new byte[(int) header.frameDirSize];
            raf.readFully(frameDirBytes);
            SbkFrameDir frameDir = SbkFrameDir.read(
                    new DataInputStream(new ByteArrayInputStream(frameDirBytes)));

            raf.seek(header.indexOffset);
            byte[] indexBytes = new byte[(int) header.indexCompressedSize];
            raf.readFully(indexBytes);
            List<SbkIndexEntry> entries = SbkIndex.read(
                    new ByteArrayInputStream(indexBytes),
                    header.algorithm,
                    header.indexCompressedSize,
                    header.indexChecksum,
                    header.formatVersion);

            // Validate every target path before writing anything, so a malicious archive cannot partially extract
            for (SbkIndexEntry entry : entries) {
                if (toExtract.contains(entry.path())) {
                    SbkReader.resolveEntryPath(outputDir, entry.path());
                }
            }

            long frameSize = header.frameSizeBytes;
            int total = toExtract.size();

            // Frame cache: frameKey → decompressed frame bytes
            Map<Long, byte[]> frameCache = new HashMap<>();
            int extracted = 0;
            for (int i = 0; i < entries.size(); i++) {
                SbkIndexEntry entry = entries.get(i);
                if (!toExtract.contains(entry.path())) {
                    continue;
                }

                Set<Long> requiredKeys = SbkFrameExtractor.requiredFrames(entry, frameSize);
                for (long key : requiredKeys) {
                    if (!frameCache.containsKey(key)) {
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

                        byte[] decompressed = SbkFrameCompressor.decompress(
                                compData, header.algorithm, fe.rawSize());
                        frameCache.put(key, decompressed);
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

                Path outFile = SbkReader.resolveEntryPath(outputDir, entry.path());
                Files.createDirectories(outFile.getParent());
                Files.write(outFile, fileBytes);
                Files.setLastModifiedTime(outFile, FileTime.fromMillis(entry.mtimeMs()));

                extracted++;
                progress.onFile(extracted, total, entry.path());
                SbkReader.evictUnneededFrames(frameCache, entries, i, frameSize);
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
            if (entryPath.isEmpty() || Path.of(entryPath).isAbsolute() || entryPath.startsWith("/") || entryPath.startsWith("\\")) {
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

    private static void checkStream(SbkIndexEntry entry, byte[] preprocessed) {
        if (SbkChecksum.xxHash32(preprocessed) != entry.streamChecksum()) {
            throw new SbkException("Checksum mismatch for " + entry.path());
        }
    }

    private static void evictUnneededFrames(Map<Long, byte[]> frameCache, List<SbkIndexEntry> entries, int currentIndex, long frameSize) {
        Set<Long> stillNeeded = new HashSet<>();
        for (int j = currentIndex + 1; j < entries.size(); j++) {
            stillNeeded.addAll(SbkFrameExtractor.requiredFrames(entries.get(j), frameSize));
        }

        frameCache.keySet().retainAll(stillNeeded);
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
