package de.melanx.simplebackups.sbk;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Directory of frame entries, one list per group.
 * On disk: for each group (IDs 0–3 in order): u32 LE frame count, then N SbkFrameEntry records.
 */
@Deprecated(forRemoval = true)
public final class SbkFrameDir {

    private static final long MAX_FRAMES_PER_GROUP = 1_000_000;
    // a frame decompresses to at most 1 GiB, so its compressed form cannot be much larger
    private static final long MAX_COMPRESSED_FRAME_SIZE = Integer.MAX_VALUE - 8;

    private final Map<SbkGroup, List<SbkFrameEntry>> frames = new EnumMap<>(SbkGroup.class);

    public SbkFrameDir() {
        for (SbkGroup g : SbkGroup.values()) {
            this.frames.put(g, new ArrayList<>());
        }
    }

    public List<SbkFrameEntry> framesFor(SbkGroup group) {
        return this.frames.get(group);
    }

    public void add(SbkGroup group, SbkFrameEntry entry) {
        this.frames.get(group).add(entry);
    }

    /**
     * Total disk size: 4 bytes per group count (4 groups) + 20 bytes per entry.
     */
    public long diskSize() {
        long size = 4L * SbkGroup.values().length; // one u32 count per group
        for (SbkGroup g : SbkGroup.values()) {
            size += (long) this.frames.get(g).size() * SbkFrameEntry.DISK_SIZE;
        }

        return size;
    }

    /**
     * Write frame dir (groups in id order 0,1,2,3).
     */
    public void write(DataOutputStream out) throws IOException {
        for (SbkGroup g : SbkGroup.values()) {
            List<SbkFrameEntry> list = this.frames.get(g);
            out.writeInt(Integer.reverseBytes(list.size()));

            for (SbkFrameEntry entry : list) {
                entry.write(out);
            }
        }
    }

    /**
     * Read frame dir from stream (groups in id order 0,1,2,3). Every frame must lie inside the archive after the
     * header, and decompress to at most {@code frameSize} bytes.
     *
     * @param frameSize  frame size from the header
     * @param fileLength length of the archive file
     * @throws SbkException if the frame directory is truncated or describes frames that cannot exist
     */
    public static SbkFrameDir read(DataInputStream in, long frameSize, long fileLength) throws IOException {
        SbkFrameDir dir = new SbkFrameDir();
        try {
            for (SbkGroup g : SbkGroup.values()) {
                long count = Integer.toUnsignedLong(Integer.reverseBytes(in.readInt()));
                if (count > MAX_FRAMES_PER_GROUP) {
                    throw new SbkException("Frame count " + count + " for group " + g + " exceeds sanity limit " + MAX_FRAMES_PER_GROUP);
                }

                for (int i = 0; i < count; i++) {
                    long frameOffset = Long.reverseBytes(in.readLong());
                    long compressedSize = Integer.toUnsignedLong(Integer.reverseBytes(in.readInt()));
                    long rawSize = Integer.toUnsignedLong(Integer.reverseBytes(in.readInt()));
                    int checksum = Integer.reverseBytes(in.readInt());

                    // compared without adding, so huge values cannot overflow
                    if (frameOffset < SbkHeader.DISK_SIZE || frameOffset > fileLength || compressedSize > fileLength - frameOffset) {
                        throw new SbkException("Frame " + i + " of group " + g + " lies outside of the archive");
                    }

                    if (rawSize > frameSize) {
                        throw new SbkException("Frame " + i + " of group " + g + " declares raw size " + rawSize + " exceeding frame size " + frameSize);
                    }

                    if (compressedSize > MAX_COMPRESSED_FRAME_SIZE) {
                        throw new SbkException("Frame " + i + " of group " + g + " is too large: " + compressedSize + " bytes");
                    }

                    dir.add(g, new SbkFrameEntry(frameOffset, (int) compressedSize, (int) rawSize, checksum));
                }
            }
        } catch (EOFException e) {
            throw new SbkException("Truncated frame directory", e);
        }

        return dir;
    }
}
