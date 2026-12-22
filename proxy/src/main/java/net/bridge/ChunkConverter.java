package net.bridge;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Java 1.14.4 LevelChunk（palette + LongArray section）→ Bedrock 0.14.3 FullChunkDataPacket data。
 *
 * <p>0.14.3 的 columns 布局（共 82432 字节，与 Nukkit ChunkRequestTask 完全一致）：
 * <pre>
 *   for x in 0..15:
 *     for z in 0..15:
 *       128 bytes blockId[y = 0..127]                 (索引 y*256 + z*16 + x)
 *       64  bytes blockData  (nibble, 偶 y 在低 4 位)  (索引 y*128 + (z*16+x)/2)
 *       64  bytes skyLight   (nibble)
 *       64  bytes blockLight (nibble)
 *   256 bytes heightMap (每列最高非空气方块 y + 1)
 *   256 bytes biomeIds
 * </pre>
 */
public final class ChunkConverter {

    private final String[] stateNames;
    private final MappingStore store;

    public ChunkConverter(MappingStore store) throws IOException {
        this.store = store;
        try (InputStream in = ChunkConverter.class.getResourceAsStream("/mappings/java114_states.json")) {
            if (in == null) {
                throw new IOException("缺少资源 /mappings/java114_states.json");
            }
            List<String> list = new Gson().fromJson(
                    new InputStreamReader(in, StandardCharsets.UTF_8),
                    new TypeToken<List<String>>() {}.getType());
            this.stateNames = list.toArray(new String[0]);
        }
    }

    public int stateCount() {
        return stateNames.length;
    }

    /** 将 Java 1.14.4 的 chunkData 转成 Bedrock 0.14.3 的 FullChunkDataPacket.data */
    public byte[] convert(JavaGameClient.Chunk chunk) {
        // 4096 个方块 × 16 个 section；每个元素编码为 (bedrockId << 4) | meta
        int[] blocks = new int[16 * 4096];
        for (int i = 0; i < blocks.length; i++) {
            blocks[i] = 0; // air
        }

        PacketBuffer buf = new PacketBuffer(chunk.data);
        int mask = chunk.bitmask;
        for (int sectionY = 0; sectionY < 16; sectionY++) {
            if ((mask & (1 << sectionY)) == 0) continue;
            if (buf.readableBytes() < 2) break;
            buf.readVarInt(); // 1.14 的 blockCount（非空气方块数量）
            int paletteLen = buf.readVarInt();
            if (paletteLen < 0 || paletteLen > 4096) break;
            int[] palette = new int[paletteLen];
            for (int i = 0; i < paletteLen; i++) {
                palette[i] = buf.readVarInt();
            }
            int dataLen = buf.readVarInt();
            if (dataLen < 0 || dataLen > 4096) break;
            long[] data = new long[dataLen];
            for (int i = 0; i < dataLen; i++) {
                data[i] = buf.readLong();
            }
            if (paletteLen == 0) continue;

            int bits = Math.max(4, ceilLog2(paletteLen));
            int bitMask = (1 << bits) - 1;
            int base = sectionY * 4096;
            for (int idx = 0; idx < 4096; idx++) {
                int paletteIdx = extract(data, idx, bits, bitMask);
                if (paletteIdx < 0 || paletteIdx >= paletteLen) continue;
                int stateId = palette[paletteIdx];
                int encoded = translateState(stateId);
                if (encoded != 0) {
                    blocks[base + idx] = encoded;
                }
            }
        }

        // 组装 82432 字节的 0.14.3 columns 数据
        byte[] out = new byte[82432];
        int off = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int colBase = z * 16 + x;
                int height = 0;
                // 128 bytes blockId
                for (int y = 0; y < 128; y++) {
                    int encoded = blocks[y * 256 + colBase];
                    int id = encoded >>> 4;
                    out[off + y] = (byte) id;
                    if (id != 0 && y + 1 > height) height = y + 1;
                }
                off += 128;
                // 64 bytes blockData / skyLight / blockLight (nibble)
                for (int y = 0; y < 128; y += 2) {
                    int m0 = blocks[y * 256 + colBase] & 0x0F;
                    int m1 = blocks[(y + 1) * 256 + colBase] & 0x0F;
                    out[off + (y >> 1)] = (byte) (m0 | (m1 << 4));
                }
                off += 64;
                for (int i = 0; i < 64; i++) out[off + i] = (byte) 0xFF; // 全亮天空光
                off += 64;
                for (int i = 0; i < 64; i++) out[off + i] = 0;
                off += 64;
                out[81920 + x * 16 + z] = (byte) height; // heightMap
                out[82176 + x * 16 + z] = 3;             // biome = plains
            }
        }
        return out;
    }

    /** 返回 (bedrockId << 4) | meta；空气返回 0 */
    private int translateState(int stateId) {
        if (stateId < 0 || stateId >= stateNames.length) return (1 << 4); // 兜底 stone
        String name = stateNames[stateId];
        if (name == null || name.equals("air") || name.equals("cave_air")) return 0;
        MappingStore.BlockMapping m = store.block(name);
        int id = m.bedrockId == MappingStore.UNKNOWN_BLOCK_ID ? 1 : m.bedrockId;
        int meta = m.meta & 0x0F;
        return (id << 4) | meta;
    }

    private static int extract(long[] data, int index, int bits, int bitMask) {
        int bitOffset = index * bits;
        int word = bitOffset >>> 6;
        int shift = bitOffset & 63;
        if (word >= data.length) return 0;
        long v = data[word] >>> shift;
        if (shift > 0 && word + 1 < data.length) {
            v |= data[word + 1] << (64 - shift);
        }
        return (int) v & bitMask;
    }

    private static int ceilLog2(int n) {
        int bits = 0;
        while ((1 << bits) < n) bits++;
        return bits;
    }
}
