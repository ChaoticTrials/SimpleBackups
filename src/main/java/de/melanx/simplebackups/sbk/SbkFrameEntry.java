package de.melanx.simplebackups.sbk;

import java.io.DataOutputStream;
import java.io.IOException;

/**
 * One frame directory entry. 20 bytes on disk (little-endian):
 * frameOffset(u64) + compressedSize(u32) + rawSize(u32) + checksum(u32). Read by {@link SbkFrameDir#read}, which
 * checks the values.
 */
@Deprecated(forRemoval = true)
public record SbkFrameEntry(long frameOffset, int compressedSize, int rawSize, int checksum) {

    public static final int DISK_SIZE = 20;

    /**
     * Write this entry in little-endian format.
     */
    public void write(DataOutputStream out) throws IOException {
        out.writeLong(Long.reverseBytes(this.frameOffset));
        out.writeInt(Integer.reverseBytes(this.compressedSize));
        out.writeInt(Integer.reverseBytes(this.rawSize));
        out.writeInt(Integer.reverseBytes(this.checksum));
    }
}
