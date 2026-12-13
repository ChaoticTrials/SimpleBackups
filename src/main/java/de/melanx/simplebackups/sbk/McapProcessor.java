package de.melanx.simplebackups.sbk;

import net.jpountz.lz4.LZ4BlockInputStream;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Converts MCA region files to/from the MCAP intermediate format used in SBK archives.
 *
 * <p>MCA format: 4096-byte location table (1024 × u32 BE), 4096-byte timestamp table,
 * then variable-length chunk sectors. Each occupied chunk sector: 4-byte BE length +
 * 1-byte compression type + compressed NBT bytes.
 *
 * <p>MCAP format:
 * <pre>
 *   magic        4 bytes   {0x4D, 0x43, 0x41, 0x50}
 *   chunk_count  u16 LE
 *   For each chunk in ascending Hilbert order:
 *     local_x    u8
 *     local_z    u8
 *     timestamp  u32 LE    last-saved time from the region's timestamp table (format version 2 and later only)
 *     raw_len    u32 LE    decompressed NBT byte count
 *     nbt_data   ...       raw (decompressed) NBT bytes
 * </pre>
 * The layout is chosen by the archive's format version, not by the stream. {@link #toMcap} always writes the
 * current layout; chunks read from a version 1 stream restore with timestamp 0.
 */
@Deprecated(forRemoval = true)
public final class McapProcessor {

    public static final byte[] MAGIC = {0x4D, 0x43, 0x41, 0x50};
    private static final int SECTOR_SIZE = 4096;
    // Set on the compression type of a chunk whose data lives in an external .mcc file
    private static final int EXTERNAL_CHUNK_FLAG = 128;
    // The location table stores the sector count in 8 bits
    private static final int MAX_SECTORS_PER_CHUNK = 255;
    // Deflate expands incompressible data by well below 0.1%, so chunks smaller than this
    // always fit into MAX_SECTORS_PER_CHUNK after recompression and need no trial compression
    private static final int RECOMPRESSION_SAFE_SIZE = 1_000_000;

    private McapProcessor() {}

    /**
     * Convert MCA bytes to MCAP bytes.
     * Reads all occupied chunks, decompresses them, sorts by Hilbert index, writes MCAP.
     */
    public static byte[] toMcap(byte[] mcaBytes) throws IOException {
        // Too short for the two header sectors, so restoring would give a different file: stored unmodified instead
        if (mcaBytes.length == 0) {
            // Minecraft leaves empty region files behind; restoring them as an empty 8 KiB region would change them
            throw new SbkUnconvertibleException("it is empty");
        }

        if (mcaBytes.length < SECTOR_SIZE * 2) {
            // a truncated region file, e.g. after the disk ran full: converting it would lose whatever it holds
            throw new SbkException("Region file is only " + mcaBytes.length + " bytes long, too short for its header");
        }

        // Read location table: 1024 u32 BE entries (z-major, x-minor)
        DataInputStream headerStream = new DataInputStream(new ByteArrayInputStream(mcaBytes, 0, SECTOR_SIZE));

        record ChunkLoc(int x, int z, int sectorOffset, int sectorCount) {}
        List<ChunkLoc> occupied = new ArrayList<>();
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                int loc = headerStream.readInt(); // BE
                int sectorOffset = (loc >>> 8) & 0xFFFFFF;
                int sectorCount = loc & 0xFF;
                if (sectorOffset != 0 && sectorCount != 0) {
                    occupied.add(new ChunkLoc(x, z, sectorOffset, sectorCount));
                }
            }
        }

        // Sort by Hilbert index
        occupied.sort(Comparator.comparingInt(c -> HilbertCurve.index(c.x(), c.z())));

        // Decompress each chunk to raw NBT
        record ChunkEntry(int x, int z, int timestamp, byte[] rawNbt) {}
        List<ChunkEntry> entries = new ArrayList<>(occupied.size());
        long unpackedSize = 0;
        for (ChunkLoc loc : occupied) {
            // Anything that does not look like a healthy region file is refused, so the caller keeps the
            // file's bytes as they are. Skipping the chunk would lose it, and a garbage location table must
            // not crash the backup either.
            long byteOffset = (long) loc.sectorOffset() * SECTOR_SIZE;
            if (loc.sectorOffset() < 2 || byteOffset + 5 > mcaBytes.length) {
                throw McapProcessor.corrupt(loc.x(), loc.z(), "its location is outside of the file");
            }

            int available = (int) (mcaBytes.length - byteOffset);
            DataInputStream chunkStream = new DataInputStream(
                    new ByteArrayInputStream(mcaBytes, (int) byteOffset, Math.min(loc.sectorCount() * SECTOR_SIZE, available)));
            int length = chunkStream.readInt(); // BE
            if (length <= 0) {
                throw McapProcessor.corrupt(loc.x(), loc.z(), "its length is " + length);
            }

            int compressionType = chunkStream.readUnsignedByte();
            byte[] compressedNbt = chunkStream.readNBytes(length - 1);
            if (compressedNbt.length != length - 1) {
                throw McapProcessor.corrupt(loc.x(), loc.z(), "it is truncated");
            }

            // all chunks are held in memory together, so the limit is for their sum
            byte[] rawNbt = McapProcessor.decompress(compressionType, compressedNbt, (int) (SbkWriter.MAX_UNPACKED_SIZE - unpackedSize));
            unpackedSize += rawNbt.length;
            McapProcessor.checkFitsInRegion(rawNbt, loc.x(), loc.z());

            // last-saved time of the chunk: big-endian u32 at slot * 4 in the second header sector
            int timestamp = McapProcessor.readIntBE(mcaBytes, SECTOR_SIZE + (loc.z() * 32 + loc.x()) * 4);
            entries.add(new ChunkEntry(loc.x(), loc.z(), timestamp, rawNbt));
        }

        // Write MCAP into an array of the exact size: a growing buffer would hold the chunks several times over
        int mcapSize = MAGIC.length + 2;
        for (ChunkEntry entry : entries) {
            mcapSize += 10 + entry.rawNbt().length; // local_x, local_z, timestamp, raw_len, nbt_data
        }

        ByteBuffer out = ByteBuffer.allocate(mcapSize).order(ByteOrder.LITTLE_ENDIAN);
        out.put(MAGIC);
        out.putShort((short) entries.size()); // chunk_count u16 LE
        for (ChunkEntry entry : entries) {
            out.put((byte) entry.x());
            out.put((byte) entry.z());
            out.putInt(entry.timestamp()); // timestamp u32 LE
            out.putInt(entry.rawNbt().length); // raw_len u32 LE
            out.put(entry.rawNbt());
        }

        return out.array();
    }

    /**
     * Convert MCAP bytes back to MCA bytes.
     * Re-compresses each chunk with zlib level 6 (type=2), rebuilds 8 KiB header.
     *
     * @param formatVersion format version of the archive the stream comes from; decides the layout
     */
    public static byte[] fromMcap(byte[] mcapBytes, int formatVersion) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(mcapBytes));

        // Validate magic
        byte[] magic = in.readNBytes(4);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new SbkException("Invalid MCAP magic");
        }

        int countLo = in.readUnsignedByte();
        int countHi = in.readUnsignedByte();
        int chunkCount = countLo | (countHi << 8);

        record ChunkData(int x, int z, int timestamp, byte[] rawNbt) {}
        List<ChunkData> chunks = new ArrayList<>(chunkCount);
        for (int i = 0; i < chunkCount; i++) {
            int x = in.readUnsignedByte();
            int z = in.readUnsignedByte();
            // version 1 streams have no timestamps, those chunks restore with 0
            int timestamp = formatVersion >= 2 ? Integer.reverseBytes(in.readInt()) : 0;
            int b0 = in.readUnsignedByte();
            int b1 = in.readUnsignedByte();
            int b2 = in.readUnsignedByte();
            int b3 = in.readUnsignedByte();
            int rawLen = b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
            byte[] rawNbt = in.readNBytes(rawLen);

            chunks.add(new ChunkData(x, z, timestamp, rawNbt));
        }

        // Re-compress each chunk with zlib level 6
        record CompressedChunk(int x, int z, int timestamp, byte[] zlibData) {}
        List<CompressedChunk> compressed = new ArrayList<>(chunks.size());
        for (ChunkData chunk : chunks) {
            byte[] zlibData = McapProcessor.zlibCompress(chunk.rawNbt(), 6);
            if (McapProcessor.sectorsFor(zlibData.length) > MAX_SECTORS_PER_CHUNK) {
                // Archives written before chunks were size-checked, or a zlib build that compresses slightly
                // worse than the one used at backup time, may still fit with the best compression level
                zlibData = McapProcessor.zlibCompress(chunk.rawNbt(), Deflater.BEST_COMPRESSION);
            }

            compressed.add(new CompressedChunk(chunk.x(), chunk.z(), chunk.timestamp(), zlibData));
        }

        // Build MCA: location table (4096 bytes) + timestamp table (4096 bytes) + chunk sectors
        // Offsets start at sector 2 (after the two header sectors)
        int[] locationTable = new int[1024]; // indexed by z*32+x
        int[] timestampTable = new int[1024]; // indexed by z*32+x, 0 for slots without a chunk
        int currentSector = 2; // sectors 0 and 1 are the header sectors

        ByteArrayOutputStream chunkDataOutputStream = new ByteArrayOutputStream();
        DataOutputStream chunkDataOut = new DataOutputStream(chunkDataOutputStream);

        for (CompressedChunk cc : compressed) {
            int idx = cc.z() * 32 + cc.x();
            byte[] zlibData = cc.zlibData();
            // chunk data: length(4 BE) + compression_type(1) + compressed_bytes
            int dataLength = 1 + zlibData.length; // compression_type + data
            int sectorCount = McapProcessor.sectorsFor(zlibData.length);
            if (sectorCount > MAX_SECTORS_PER_CHUNK) {
                throw new SbkException("Chunk " + cc.x() + "," + cc.z() + " needs " + sectorCount + " sectors, which does not fit into a region file");
            }

            // write chunk: 4-byte BE length + 1-byte type + data + padding to sector boundary
            chunkDataOut.writeInt(dataLength); // BE length (includes type byte)
            chunkDataOut.writeByte(2); // zlib
            chunkDataOut.write(zlibData);
            // pad to sector boundary
            int written = 4 + 1 + zlibData.length;
            int padded = sectorCount * SECTOR_SIZE;
            for (int p = written; p < padded; p++) chunkDataOut.writeByte(0);

            locationTable[idx] = ((currentSector & 0xFFFFFF) << 8) | (sectorCount & 0xFF);
            timestampTable[idx] = cc.timestamp();
            currentSector += sectorCount;
        }

        chunkDataOut.flush();
        byte[] chunkData = chunkDataOutputStream.toByteArray();

        ByteArrayOutputStream mcaOutputStream = new ByteArrayOutputStream(SECTOR_SIZE * 2 + chunkData.length);
        DataOutputStream mcaOut = new DataOutputStream(mcaOutputStream);
        for (int i = 0; i < 1024; i++) {
            mcaOut.writeInt(locationTable[i]); // location table (1024 × u32 BE)
        }

        for (int i = 0; i < 1024; i++) {
            mcaOut.writeInt(timestampTable[i]); // timestamp table (1024 × u32 BE)
        }

        mcaOut.write(chunkData);
        mcaOut.flush();

        return mcaOutputStream.toByteArray();
    }

    /**
     * Restoring recompresses every chunk with zlib. A chunk that would then need more sectors than a region file
     * can address cannot be restored (vanilla would store it in an external .mcc file), so refuse it here and
     * let the caller store the region file unmodified. This checks the level restoring uses first; restoring
     * falls back to the best level, which leaves a margin for a zlib build that compresses slightly worse.
     */
    private static void checkFitsInRegion(byte[] rawNbt, int x, int z) throws IOException {
        if (rawNbt.length <= RECOMPRESSION_SAFE_SIZE) {
            return;
        }

        if (McapProcessor.sectorsFor(McapProcessor.zlibCompress(rawNbt, 6).length) > MAX_SECTORS_PER_CHUNK) {
            throw new SbkUnconvertibleException("chunk " + x + "," + z + " is too large to be stored inside a region file after recompression");
        }
    }

    /**
     * Sectors a chunk occupies in a region file: 4-byte length + 1-byte compression type + data, padded.
     */
    private static int sectorsFor(int compressedLength) {
        return (4 + 1 + compressedLength + SECTOR_SIZE - 1) / SECTOR_SIZE;
    }

    private static int readIntBE(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24) | ((bytes[offset + 1] & 0xFF) << 16) | ((bytes[offset + 2] & 0xFF) << 8) | (bytes[offset + 3] & 0xFF);
    }

    private static SbkException corrupt(int x, int z, String reason) {
        return new SbkException("Corrupt region file, chunk " + x + "," + z + ": " + reason);
    }

    private static byte[] decompress(int compressionType, byte[] data, int limit) throws IOException {
        if ((compressionType & EXTERNAL_CHUNK_FLAG) != 0) {
            // vanilla stores chunks larger than about 1 MB in a separate c.<x>.<z>.mcc file
            throw new SbkUnconvertibleException("it has chunks stored in external .mcc files");
        }

        return switch(compressionType) {
            case 1 -> { // gzip
                try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(data))) {
                    yield SbkWriter.readUnpacked(gzip, limit);
                }
            }
            case 2 -> { // zlib
                try (InflaterInputStream inflater = new InflaterInputStream(new ByteArrayInputStream(data))) {
                    yield SbkWriter.readUnpacked(inflater, limit);
                }
            }
            case 3 -> { // uncompressed
                if (data.length > limit) {
                    throw SbkWriter.tooLargeUnpacked();
                }

                yield data;
            }
            case 4 -> { // lz4 (vanilla writes lz4-java's block stream format)
                try (LZ4BlockInputStream lz4 = LZ4BlockInputStream.newBuilder().build(new ByteArrayInputStream(data))) {
                    yield SbkWriter.readUnpacked(lz4, limit);
                }
            }
            default -> throw new SbkException("Unknown MCA compression type: " + compressionType);
        };
    }

    private static byte[] zlibCompress(byte[] data, int level) throws IOException {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(level);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(outputStream, deflater)) {
            dos.write(data);
        } finally {
            deflater.end();
        }

        return outputStream.toByteArray();
    }
}
