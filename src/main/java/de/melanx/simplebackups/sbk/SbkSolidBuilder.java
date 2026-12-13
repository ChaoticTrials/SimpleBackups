package de.melanx.simplebackups.sbk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Tracks per-file stream offsets and index entries for one {@link SbkGroup}.
 *
 * <p>This class does not buffer file bytes. Actual frame building and writing
 * is handled by {@link SbkWriter}, which calls {@link #add} after writing each
 * file's preprocessed bytes into the current frame buffer.
 */
@Deprecated(forRemoval = true)
public final class SbkSolidBuilder {

    private final SbkGroup group;
    private long solidStreamOffset = 0;
    private final List<SbkIndexEntry> entries = new ArrayList<>();

    /**
     * @param group the file group this builder handles
     */
    public SbkSolidBuilder(SbkGroup group) {
        this.group = group;
    }

    /**
     * Records a file that has been appended to the solid stream.
     *
     * <p>Must be called in the same order files are written into the stream
     * so that {@code streamOffset} values are assigned correctly.
     *
     * @param relativePath  forward-slash relative archive path
     * @param streamRawSize byte count of the preprocessed data in the solid stream
     * @param originalSize  file size before preprocessing
     * @param mtimeMs       last-modified time in milliseconds since Unix epoch
     * @param checksum       xxHash32 of the original file bytes (before preprocessing)
     * @param streamChecksum xxHash32 of the preprocessed bytes in the solid stream
     */
    public void add(String relativePath, long streamRawSize, long originalSize, long mtimeMs, int checksum, int streamChecksum) {
        this.entries.add(
                new SbkIndexEntry(
                        relativePath,
                        mtimeMs,
                        this.group,
                        this.solidStreamOffset,
                        streamRawSize,
                        originalSize,
                        checksum,
                        streamChecksum
                )
        );
        this.solidStreamOffset += streamRawSize;
    }

    /**
     * Steps over bytes that were written into the solid stream but belong to no file, because reading the file
     * failed after part of it had already been written. No entry refers to them.
     */
    public void skip(long bytes) {
        this.solidStreamOffset += bytes;
    }

    /**
     * Returns the index entries for all files added so far.
     *
     * @return unmodifiable list of index entries in insertion order
     */
    public List<SbkIndexEntry> entries() {
        return Collections.unmodifiableList(this.entries);
    }
}
