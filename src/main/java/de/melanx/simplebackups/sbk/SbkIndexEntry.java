package de.melanx.simplebackups.sbk;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Variable-length index entry for one file in the SBK archive.
 * On disk (all LE):
 * path_len(u16) + path(UTF-8) + mtime_ms(i64) + group_id(u8) +
 * stream_offset(u64) + stream_raw_size(u64) + original_size(u64) + file_checksum(u32) +
 * stream_checksum(u32, format version 2 and later only)
 *
 * <p>{@code streamChecksum} is the xxHash32 of the preprocessed bytes in the solid stream. Entries read from a
 * version 1 archive have none; it is 0 there and must not be checked.
 */
@Deprecated(forRemoval = true)
public record SbkIndexEntry(String path, long mtimeMs, SbkGroup group, long streamOffset, long streamRawSize, long originalSize, int fileChecksum, int streamChecksum) {

    public void write(DataOutputStream out) throws IOException {
        byte[] pathBytes = this.path.getBytes(StandardCharsets.UTF_8);

        // path_len u16 LE
        out.writeByte(pathBytes.length & 0xFF);
        out.writeByte((pathBytes.length >>> 8) & 0xFF);

        // path bytes
        out.write(pathBytes);

        // mtime_ms i64 LE
        out.writeLong(Long.reverseBytes(this.mtimeMs));

        // group_id u8
        out.writeByte(this.group.id);

        // stream_offset u64 LE
        out.writeLong(Long.reverseBytes(this.streamOffset));

        // stream_raw_size u64 LE
        out.writeLong(Long.reverseBytes(this.streamRawSize));

        // original_size u64 LE
        out.writeLong(Long.reverseBytes(this.originalSize));

        // file_checksum u32 LE
        out.writeInt(Integer.reverseBytes(this.fileChecksum));

        // stream_checksum u32 LE (entries are always written in the current format version)
        out.writeInt(Integer.reverseBytes(this.streamChecksum));
    }

    public static SbkIndexEntry read(DataInputStream in, int formatVersion) throws IOException {
        // path_len u16 LE
        int lo = in.readUnsignedByte();
        int hi = in.readUnsignedByte();
        int pathLen = lo | (hi << 8);

        // path bytes
        byte[] pathBytes = new byte[pathLen];
        in.readFully(pathBytes);
        String path;
        try {
            // decoding leniently would replace invalid bytes and restore the file under another name
            path = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(pathBytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new SbkException("Invalid UTF-8 in index path", e);
        }

        // mtime_ms i64 LE
        long mtimeMs = Long.reverseBytes(in.readLong());

        // group_id u8
        int groupId = in.readUnsignedByte();
        SbkGroup group = SbkGroup.fromId(groupId);
        if (group == null) {
            throw new SbkException("Unknown group id: " + groupId);
        }

        // stream_offset u64 LE
        long streamOffset = Long.reverseBytes(in.readLong());

        // stream_raw_size u64 LE
        long streamRawSize = Long.reverseBytes(in.readLong());

        // original_size u64 LE
        long originalSize = Long.reverseBytes(in.readLong());

        // file_checksum u32 LE
        int fileChecksum = Integer.reverseBytes(in.readInt());

        // stream_checksum u32 LE, only since format version 2
        int streamChecksum = formatVersion >= 2 ? Integer.reverseBytes(in.readInt()) : 0;

        return new SbkIndexEntry(path, mtimeMs, group, streamOffset, streamRawSize, originalSize, fileChecksum, streamChecksum);
    }
}
