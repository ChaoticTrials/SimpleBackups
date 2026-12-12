package de.melanx.simplebackups.sbk;

import de.melanx.simplebackups.SimpleBackups;
import de.melanx.simplebackups.ToolsLoader;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPInputStream;

/**
 * Compresses a list of files into an SBK archive.
 *
 * <h2>Algorithm selection</h2>
 * <p>The preferred algorithm is read from {@link SbkWriteOptions#preferredAlgorithm}.
 * If the corresponding library is not available, the algorithm is automatically switched to the other one.
 * If neither is available, an {@link SbkException} is thrown.
 *
 * <h2>Compression pipeline</h2>
 * <ol>
 *   <li>Classify each file by extension into its {@link SbkGroup}.</li>
 *   <li>Sort within each group by relative path (deterministic output).</li>
 *   <li>Preprocess: MCA → MCAP, NBT → raw NBT, JSON → whitespace between tokens removed (strict JSON only).
 *       Files that cannot be converted, or are too large to convert in memory, are stored as RAW instead. RAW
 *       files are streamed verbatim and never held in memory as a whole.</li>
 *   <li>Stream preprocessed bytes into a per-group frame buffer (≤ 16 MiB).
 *       Full frames are submitted to a thread pool for parallel compression while
 *       the main thread continues preprocessing. Compressed frames are written in
 *       submission order.</li>
 *   <li>Write: placeholder header → frame data → frame directory → XZ/zstd index →
 *       seek back and write final header.</li>
 * </ol>
 *
 * <h2>On-disk layout</h2>
 * <pre>
 *   [79-byte header]
 *   [frame data - groups: MCA, NBT, JSON, RAW in order]
 *   [frame directory]   ← header.frameDirOffset points here
 *   [compressed index block]   ← header.indexOffset points here
 * </pre>
 */
public final class SbkWriter {

    /**
     * Larger MCA, NBT and JSON files are stored unmodified: preprocessing holds the whole file and its converted form
     * in memory. Region files are far smaller in practice; this only keeps unusual files from exhausting the heap.
     */
    private static final long MAX_PREPROCESS_SIZE = 64L * 1024 * 1024;
    /**
     * Larger unpacked NBT data (a whole NBT file, or all chunks of a region file together) is not converted either.
     * A small file can unpack to far more than its size; it is held in memory while writing and restoring.
     */
    static final int MAX_UNPACKED_SIZE = 128 * 1024 * 1024;
    private static final int RAW_READ_BUFFER_SIZE = 1024 * 1024;
    /** Appended to the name of an archive while it is written; see {@link #partFile}. */
    public static final String PART_SUFFIX = ".part";
    /** The part files of the archives being written right now, see {@link #isBeingWritten}. */
    private static final Set<Path> WRITING = ConcurrentHashMap.newKeySet();

    private SbkWriter() {}

    private record PendingFrame(int rawSize, Future<byte[]> future) {}

    /**
     * Compresses the given files into {@code outputFile}.
     *
     * @param sourceDir  root directory; used to compute relative paths
     * @param files      pre-filtered list of absolute file paths to the archive
     * @param levelName  world name path, prepended to relative paths in the index
     * @param outputFile target {@code .sbk} file; created or overwritten. The archive is written to
     *                   {@code <outputFile>.part} and only renamed to this name once it is complete and on disk.
     * @param options     compression parameters
     * @param onReadError decides whether a file that cannot be read is left out or aborts the archive
     * @param progress    progress callback
     * @return number of files written
     */
    public static long compress(Path sourceDir, List<Path> files, Path levelName, Path outputFile, SbkWriteOptions options, SbkReadErrorHandler onReadError, SbkProgress progress) throws IOException {
        SbkAlgorithm algorithm = SbkWriter.resolveAlgorithm(options.preferredAlgorithm);
        int level = options.lzmaPreset;

        int nThreads = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        int maxInFlight = nThreads * 2;

        // The header is only valid at the very end. Until then the archive has a name that is no backup, so a crash
        // or power loss cannot leave a file behind that looks like one.
        Path partFile = SbkWriter.partFile(outputFile);
        Path writingKey = partFile.toAbsolutePath().normalize();
        if (!SbkWriter.WRITING.add(writingKey)) {
            throw new IOException("Archive " + outputFile + " is already being written");
        }

        ExecutorService pool = Executors.newFixedThreadPool(nThreads);
        try {
            long written = SbkWriter.doCompress(sourceDir, files, levelName, partFile, algorithm, level, maxInFlight, pool, onReadError, progress);
            SbkWriter.moveIntoPlace(partFile, outputFile);
            return written;
        } catch (Throwable t) {
            // frames still waiting to be compressed are no longer needed
            pool.shutdownNow();
            try {
                Files.deleteIfExists(partFile);
            } catch (IOException e) {
                t.addSuppressed(e);
            }

            throw t;
        } finally {
            pool.shutdown();
            SbkWriter.WRITING.remove(writingKey);
        }
    }

    /**
     * Joins the path components with {@code /}, the separator of archive paths. Replacing {@code \\} in the whole path
     * instead would turn a Linux or macOS file named {@code a\\b} into a directory {@code a} with a file {@code b}.
     * The level name is the archive's own prefix, not a stored file name; a backslash in it stays a separator, as it
     * always was.
     *
     * @return the archive path, or {@code null} if a file name cannot be stored, see {@link #unsupportedName}
     */
    static String archivePath(Path levelName, Path relative) {
        if (SbkWriter.unsupportedName(relative) != null) {
            return null;
        }

        StringJoiner joiner = new StringJoiner("/");
        for (Path component : levelName) {
            String name = component.toString();
            if (!name.isEmpty()) {
                joiner.add(name.replace('\\', '/'));
            }
        }

        for (Path component : relative) {
            joiner.add(component.toString());
        }

        return joiner.toString();
    }

    /**
     * Index paths must restore to the original file and be unique, so two kinds of names are left out:
     * <ul>
     *     <li>names containing a backslash: readers refuse those, as they could be taken for a separator on Windows</li>
     *     <li>names that Java cannot decode with the file name encoding of the process: on Linux a name is any sequence
     *     of bytes, and Java replaces what it cannot decode with U+FFFD. Stored like that, the file would be
     *     restored under another name, and two such names could become the same path. This affects names that are not
     *     valid UTF-8, and every non-ASCII name when Java runs in the C or POSIX locale.</li>
     * </ul>
     *
     * @return why the file cannot be stored, or {@code null} if it can
     */
    static String unsupportedName(Path relative) {
        for (Path component : relative) {
            String name = component.toString();
            if (name.indexOf('\\') >= 0) {
                return "File names containing a backslash cannot be stored in SBK archives";
            }

            if (!SbkWriter.decodesFaithfully(component, name)) {
                String encoding = System.getProperty("sun.jnu.encoding", "unknown");
                return "File names that cannot be decoded with the file name encoding of this Java process (" + encoding
                        + ") cannot be stored in SBK archives"
                        + (encoding.equalsIgnoreCase("UTF-8") ? "" : "; start Java with a UTF-8 locale, such as LANG=C.UTF-8, to back them up");
            }
        }

        return null;
    }

    /**
     * Decoding replaces only with U+FFFD. A name that contains it can still be genuine, so it is encoded back: a path
     * keeps the bytes of the name it was read from, and one made from the decoded name holds the same bytes only if
     * nothing was replaced. Not done for every name, as macOS changes the Unicode normalization when encoding.
     */
    private static boolean decodesFaithfully(Path component, String name) {
        if (name.indexOf('\uFFFD') < 0) {
            return true;
        }

        try {
            return component.getFileSystem().getPath(name).equals(component);
        } catch (InvalidPathException e) {
            // the replacement character cannot be encoded back, e.g. in the C locale
            return false;
        }
    }

    /**
     * The name an archive has while it is written. Files with this name are never complete backups and can be deleted
     * when nothing is being written, see {@link #PART_SUFFIX}.
     */
    public static Path partFile(Path outputFile) {
        return outputFile.resolveSibling(outputFile.getFileName() + PART_SUFFIX);
    }

    /**
     * Whether this process is writing an archive under this part file name right now. A part file that is not being
     * written was left behind by a crash and can be deleted.
     */
    public static boolean isBeingWritten(Path partFile) {
        return SbkWriter.WRITING.contains(partFile.toAbsolutePath().normalize());
    }

    /**
     * Gives a complete file, already synced to disk, its final name, replacing a file of that name.
     */
    public static void moveIntoPlace(Path partFile, Path target) throws IOException {
        try {
            Files.move(partFile, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(partFile, target, StandardCopyOption.REPLACE_EXISTING);
        }

        SbkWriter.syncDirectory(target.toAbsolutePath().getParent());
    }

    /**
     * Makes the rename durable. Only possible where directories can be opened, which excludes Windows; there the
     * rename is still atomic, but may be lost on power loss.
     */
    private static void syncDirectory(Path dir) {
        if (dir == null) {
            return;
        }

        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException ignored) {
            // not supported on this platform
        }
    }

    private static long doCompress(Path sourceDir, List<Path> files, Path levelName, Path partFile, SbkAlgorithm algorithm, int level, int maxInFlight, ExecutorService pool, SbkReadErrorHandler onReadError, SbkProgress progress) throws IOException {
        // --- Classify + sort ---
        Map<SbkGroup, List<Path>> byGroup = new EnumMap<>(SbkGroup.class);
        for (SbkGroup g : SbkGroup.values()) byGroup.put(g, new ArrayList<>());
        int unsupported = 0;
        for (Path file : files) {
            String unsupportedName = SbkWriter.unsupportedName(sourceDir.relativize(file));
            if (unsupportedName != null) {
                // reported like a file that cannot be read: skipped and listed, or the backup fails
                unsupported++;
                onReadError.handle(file, new IOException(unsupportedName + ": " + file));
                continue;
            }

            byGroup.get(SbkGroup.classify(sourceDir.relativize(file))).add(file);
        }

        Comparator<Path> byRelativePath = Comparator.comparing(p -> sourceDir.relativize(p).toString());
        for (SbkGroup g : SbkGroup.values()) {
            byGroup.get(g).sort(byRelativePath);
        }

        int totalFiles = files.size() - unsupported;
        int[] completed = {0};

        Map<SbkGroup, SbkSolidBuilder> builders = new EnumMap<>(SbkGroup.class);
        for (SbkGroup g : SbkGroup.values()) {
            builders.put(g, new SbkSolidBuilder(g));
        }

        SbkFrameDir frameDir = new SbkFrameDir();
        long writtenFiles = 0;

        // a leftover of an earlier attempt that did not finish
        Files.deleteIfExists(partFile);
        try (RandomAccessFile randomAccessFile = new RandomAccessFile(partFile.toFile(), "rw")) {

            // Write placeholder header
            randomAccessFile.write(new byte[SbkHeader.DISK_SIZE]);

            // --- Per-group streaming write with parallel frame compression ---
            for (SbkGroup group : SbkGroup.values()) {
                SbkSolidBuilder builder = builders.get(group);
                FrameSink sink = new FrameSink(randomAccessFile, pool, algorithm, level, maxInFlight, group, frameDir);

                if (group == SbkGroup.RAW) {
                    // files that could not be preprocessed by an earlier group were added here
                    byGroup.get(group).sort(byRelativePath);
                }

                for (Path file : byGroup.get(group)) {
                    Path rel = sourceDir.relativize(file);
                    String archivePathStr = SbkWriter.archivePath(levelName, rel);

                    // Only reading and preprocessing a file can fail per file. Errors while compressing or writing frames
                    // are not caught here: the frame directory and index would no longer match the data, so they abort
                    // the archive instead of giving later files the wrong contents.
                    if (group == SbkGroup.RAW) {
                        // streamed into the frames, so a file is never held in memory as a whole, however large it is
                        SbkWriter.appendRaw(file, archivePathStr, builder, sink, onReadError);
                    } else {
                        byte[] preprocessed = null;
                        long originalSize = 0;
                        long mtimeMs = 0;
                        int fileChecksum = 0;
                        try {
                            if (Files.size(file) > MAX_PREPROCESS_SIZE) {
                                // preprocessing needs the file and its converted form in memory
                                SimpleBackups.LOGGER.debug("[SBK] Storing {} unmodified, it is too large to preprocess as {}", file, group);
                                byGroup.get(SbkGroup.RAW).add(file);
                                continue;
                            }

                            byte[] rawBytes = Files.readAllBytes(file);
                            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
                            mtimeMs = attrs.lastModifiedTime().toMillis();
                            originalSize = rawBytes.length;
                            fileChecksum = SbkChecksum.xxHash32(rawBytes);

                            try {
                                preprocessed = SbkWriter.preprocess(group, rawBytes);
                            } catch (IOException | RuntimeException e) {
                                // keep the file as it is instead of losing it or failing the whole backup
                                if (e instanceof SbkUnconvertibleException) {
                                    // healthy file, e.g. a region file with externally stored chunks: happens on every backup
                                    SimpleBackups.LOGGER.debug("[SBK] Storing {} unmodified, it cannot be preprocessed as {}: {}", file, group, e.getMessage());
                                } else if (e instanceof IOException || e instanceof SbkException) {
                                    // damaged file or unknown compression type
                                    SimpleBackups.LOGGER.warn("[SBK] Cannot preprocess {} as {}, storing it unmodified instead: {}", file, group, e.getMessage());
                                } else {
                                    // input that preprocessing does not check for: a bug, so keep the stack trace
                                    SimpleBackups.LOGGER.warn("[SBK] Unexpected error while preprocessing {} as {}, storing it unmodified instead", file, group, e);
                                }

                                byGroup.get(SbkGroup.RAW).add(file);
                                continue;
                            }
                        } catch (IOException e) {
                            // skips the file or aborts the archive, as the caller decides
                            onReadError.handle(file, e);
                        }

                        if (preprocessed != null) {
                            builder.add(archivePathStr, preprocessed.length, originalSize, mtimeMs, fileChecksum, SbkChecksum.xxHash32(preprocessed));
                            sink.write(preprocessed, 0, preprocessed.length);
                        }
                    }

                    completed[0]++;
                    progress.onFile(completed[0], totalFiles, archivePathStr);
                }

                sink.finish();
            }

            // --- Write frame directory ---
            long frameDirOffset = randomAccessFile.getFilePointer();
            ByteArrayOutputStream frameDirOutputStream = new ByteArrayOutputStream();
            frameDir.write(new DataOutputStream(frameDirOutputStream));
            long frameDirSize = frameDirOutputStream.size();
            randomAccessFile.write(frameDirOutputStream.toByteArray());

            // --- Write compressed index (last, after frame directory) ---
            long indexOffset = randomAccessFile.getFilePointer();
            List<SbkIndexEntry> allEntries = new ArrayList<>();
            for (SbkGroup g : SbkGroup.values()) allEntries.addAll(builders.get(g).entries());

            ByteArrayOutputStream indexOutputStream = new ByteArrayOutputStream();
            SbkIndex.WriteResult indexResult = SbkIndex.write(allEntries, algorithm, level, indexOutputStream);
            randomAccessFile.write(indexOutputStream.toByteArray());

            // --- Seek back to 0 and write the final header ---
            writtenFiles = allEntries.size();
            SbkHeader finalHeader = new SbkHeader(
                    SbkHeader.FORMAT_VERSION, 0, algorithm,
                    writtenFiles,
                    SbkHeader.DEFAULT_FRAME_SIZE,
                    frameDirOffset, frameDirSize,
                    indexOffset,
                    indexResult.compressedSize(),
                    indexResult.rawSize(),
                    indexResult.checksum()
            );
            randomAccessFile.seek(0);
            ByteArrayOutputStream headerOutputStream = new ByteArrayOutputStream(SbkHeader.DISK_SIZE);
            finalHeader.write(headerOutputStream);
            randomAccessFile.write(headerOutputStream.toByteArray());
            // on disk before it is renamed to its final name, so the rename never points at missing data
            randomAccessFile.getFD().sync();
        }

        return writtenFiles;
    }

    /**
     * Resolves the actual algorithm to use. Falls back to the other algorithm if only one is available.
     *
     * @throws SbkException if neither algorithm is available
     */
    private static SbkAlgorithm resolveAlgorithm(SbkAlgorithm preferred) {
        if (!ToolsLoader.isLzmaAvailable() && !ToolsLoader.isZstdAvailable()) {
            throw new SbkException(
                    "Neither xz-java nor zstd-jni are available in external-dependencies. " +
                            "Download them and place them in the external-dependencies directory.");
        }

        if (preferred == SbkAlgorithm.LZMA2 && !ToolsLoader.isLzmaAvailable()) {
            SimpleBackups.LOGGER.warn(
                    "[SBK] xz-java not found in external-dependencies. Falling back to zstd. To use lzma2, download xz-java and place it in {}.",
                    ToolsLoader.RELATIVE_TOOLS_DIR);

            return SbkWriter.resolveAlgorithm(SbkAlgorithm.ZSTD);
        }

        if (preferred == SbkAlgorithm.ZSTD && !ToolsLoader.isZstdAvailable()) {
            SimpleBackups.LOGGER.warn(
                    "[SBK] zstd-jni not found in external-dependencies. Falling back to lzma2. To use zstd, download zstd-jni and place it in {}.",
                    ToolsLoader.RELATIVE_TOOLS_DIR);

            return SbkAlgorithm.LZMA2;
        }

        return preferred;
    }

    /**
     * Streams a file into the RAW group without holding it in memory. A read error after part of the file was
     * written leaves those bytes in the stream without an index entry; they are skipped, not given to the next file.
     */
    private static void appendRaw(Path file, String archivePath, SbkSolidBuilder builder, FrameSink sink, SbkReadErrorHandler onReadError) throws IOException {
        InputStream in;
        try {
            in = Files.newInputStream(file);
        } catch (IOException e) {
            onReadError.handle(file, e);
            return;
        }

        SbkChecksum.Hasher hasher = new SbkChecksum.Hasher();
        byte[] buffer = new byte[RAW_READ_BUFFER_SIZE];
        long size = 0;
        IOException readError = null;
        try {
            while (true) {
                int read;
                try {
                    read = in.read(buffer);
                } catch (IOException e) {
                    readError = e;
                    break;
                }

                if (read == -1) {
                    break;
                }

                hasher.update(buffer, 0, read);
                size += read;
                // not inside the catch above: frame errors abort the archive
                sink.write(buffer, 0, read);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // everything needed has been read or the archive is aborted anyway
            }
        }

        long mtimeMs = 0;
        if (readError == null) {
            try {
                mtimeMs = Files.getLastModifiedTime(file).toMillis();
            } catch (IOException e) {
                readError = e;
            }
        }

        if (readError != null) {
            builder.skip(size);
            onReadError.handle(file, readError);
            return;
        }

        // stored unmodified, so the stream checksum is the file checksum
        int checksum = hasher.digest();
        builder.add(archivePath, size, size, mtimeMs, checksum, checksum);
    }

    /**
     * Cuts the solid stream of one group into frames, compresses them in parallel and writes them in order.
     */
    private static final class FrameSink {

        private final RandomAccessFile raf;
        private final ExecutorService pool;
        private final SbkAlgorithm algorithm;
        private final int level;
        private final int maxInFlight;
        private final SbkGroup group;
        private final SbkFrameDir frameDir;
        private final ByteArrayOutputStream frameBuffer = new ByteArrayOutputStream((int) SbkHeader.DEFAULT_FRAME_SIZE);
        private final Deque<PendingFrame> inFlight = new ArrayDeque<>();

        private FrameSink(RandomAccessFile raf, ExecutorService pool, SbkAlgorithm algorithm, int level, int maxInFlight, SbkGroup group, SbkFrameDir frameDir) {
            this.raf = raf;
            this.pool = pool;
            this.algorithm = algorithm;
            this.level = level;
            this.maxInFlight = maxInFlight;
            this.group = group;
            this.frameDir = frameDir;
        }

        void write(byte[] data, int offset, int length) throws IOException {
            int written = 0;
            while (written < length) {
                int space = (int) (SbkHeader.DEFAULT_FRAME_SIZE - this.frameBuffer.size());
                int toWrite = Math.min(space, length - written);
                this.frameBuffer.write(data, offset + written, toWrite);
                written += toWrite;

                if (this.frameBuffer.size() >= SbkHeader.DEFAULT_FRAME_SIZE) {
                    SbkWriter.submitFrame(this.frameBuffer, this.pool, this.algorithm, this.level, this.inFlight);
                    if (this.inFlight.size() >= this.maxInFlight) {
                        SbkWriter.drainOldest(this.raf, this.inFlight, this.group, this.frameDir);
                    }
                }
            }
        }

        void finish() throws IOException {
            if (this.frameBuffer.size() > 0) {
                SbkWriter.submitFrame(this.frameBuffer, this.pool, this.algorithm, this.level, this.inFlight);
            }

            SbkWriter.drainAll(this.raf, this.inFlight, this.group, this.frameDir);
        }
    }

    private static void submitFrame(ByteArrayOutputStream frameBuffer, ExecutorService pool, SbkAlgorithm algorithm, int level, Deque<PendingFrame> inFlight) {
        byte[] raw = frameBuffer.toByteArray();
        int rawSize = raw.length;
        Future<byte[]> future = pool.submit(() -> SbkFrameCompressor.compress(raw, algorithm, level));

        inFlight.add(new PendingFrame(rawSize, future));
        frameBuffer.reset();
    }

    private static void drainOldest(RandomAccessFile raf, Deque<PendingFrame> inFlight, SbkGroup group, SbkFrameDir frameDir) throws IOException {
        PendingFrame pf = inFlight.poll();
        if (pf != null) {
            SbkWriter.writeCompressedFrame(raf, pf, group, frameDir);
        }
    }

    private static void drainAll(RandomAccessFile raf, Deque<PendingFrame> inFlight, SbkGroup group, SbkFrameDir frameDir) throws IOException {
        while (!inFlight.isEmpty()) {
            SbkWriter.drainOldest(raf, inFlight, group, frameDir);
        }
    }

    private static void writeCompressedFrame(RandomAccessFile raf, PendingFrame pf, SbkGroup group, SbkFrameDir frameDir) throws IOException {
        byte[] compressed;
        try {
            compressed = pf.future().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SbkException("Frame compression interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioe) throw ioe;
            throw new SbkException("Frame compression failed", cause);
        }

        long frameOffset = raf.getFilePointer();
        raf.write(compressed);
        int checksum = SbkChecksum.xxHash32(compressed);

        frameDir.add(group, new SbkFrameEntry(frameOffset, compressed.length, pf.rawSize(), checksum));
    }

    private static byte[] preprocess(SbkGroup group, byte[] bytes) throws IOException {
        return switch(group) {
            case MCA -> McapProcessor.toMcap(bytes);
            case NBT -> SbkWriter.stripGzip(bytes);
            case JSON -> JsonMinifier.minify(bytes);
            case RAW -> throw new IllegalArgumentException("RAW files are streamed, not preprocessed");
        };
    }

    /**
     * Files that are not valid gzip (some mods write uncompressed or damaged .dat files) throw, so the caller stores
     * them unmodified. The reader always gzips NBT files again, which would otherwise change such files.
     */
    private static byte[] stripGzip(byte[] bytes) throws IOException {
        if (bytes.length < 2 || (bytes[0] & 0xFF) != 0x1F || (bytes[1] & 0xFF) != 0x8B) {
            // not gzip at all (uncompressed NBT or empty), as opposed to damaged gzip data below
            throw new SbkUnconvertibleException("it is not gzip-compressed");
        }

        // the gzip trailer holds the unpacked size (modulo 2^32, of the last member only): refuse obvious cases before
        // unpacking anything, readUnpacked catches the rest
        if (bytes.length >= 18 && Integer.toUnsignedLong(SbkWriter.getIntLE(bytes, bytes.length - 4)) > MAX_UNPACKED_SIZE) {
            throw SbkWriter.tooLargeUnpacked();
        }

        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return SbkWriter.readUnpacked(gzip, MAX_UNPACKED_SIZE);
        }
    }

    /**
     * Reads the rest of {@code in}, but refuses data larger than {@code limit} before it is all in memory, so the
     * caller stores the file unmodified instead. Up to about twice {@code limit} is in memory while reading.
     */
    static byte[] readUnpacked(InputStream in, int limit) throws IOException {
        // readNBytes grows its buffer as data arrives instead of allocating the whole limit up front
        byte[] data = in.readNBytes(limit + 1);
        if (data.length > limit) {
            throw SbkWriter.tooLargeUnpacked();
        }

        return data;
    }

    private static int getIntLE(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8) | ((bytes[offset + 2] & 0xFF) << 16) | ((bytes[offset + 3] & 0xFF) << 24);
    }

    static SbkUnconvertibleException tooLargeUnpacked() {
        return new SbkUnconvertibleException("it unpacks to more than " + (MAX_UNPACKED_SIZE >> 20) + " MiB");
    }
}
