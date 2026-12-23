package net.bridge.sync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * Bedrock 0.14.3 区块 columns 编解码（82432 字节，与 Nukkit ChunkRequestTask 完全一致）。
 * 方块索引约定：blocks[y * 256 + z * 16 + x] = (bedrockId << 4) | meta，y ∈ [0,128)。
 */
public final class BedrockChunkCodec {

    public static final int COLUMNS_LEN = 82432;
    public static final int HEIGHT = 128;

    private BedrockChunkCodec() {}

    /** 16*16*128 个 (id<<4|meta) → 82432 字节 columns */
    public static byte[] encode(int[] blocks) {
        byte[] out = new byte[COLUMNS_LEN];
        int off = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int colBase = z * 16 + x;
                int height = 0;
                for (int y = 0; y < HEIGHT; y++) {
                    int encoded = blocks[y * 256 + colBase];
                    int id = encoded >>> 4;
                    out[off + y] = (byte) id;
                    if (id != 0 && y + 1 > height) height = y + 1;
                }
                off += 128;
                for (int y = 0; y < HEIGHT; y += 2) {
                    int m0 = blocks[y * 256 + colBase] & 0x0F;
                    int m1 = blocks[(y + 1) * 256 + colBase] & 0x0F;
                    out[off + (y >> 1)] = (byte) (m0 | (m1 << 4));
                }
                off += 64;
                for (int i = 0; i < 64; i++) out[off + i] = (byte) 0xFF; // skyLight 全亮
                off += 64;
                off += 64; // blockLight 全 0
                out[81920 + x * 16 + z] = (byte) height;
                out[82176 + x * 16 + z] = 3; // plains
            }
        }
        return out;
    }

    /** 82432 字节 columns → 16*16*128 个 (id<<4|meta) */
    public static int[] decode(byte[] columns) {
        int[] blocks = new int[HEIGHT * 256];
        if (columns == null || columns.length < COLUMNS_LEN) return blocks;
        int off = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int colBase = z * 16 + x;
                for (int y = 0; y < HEIGHT; y++) {
                    blocks[y * 256 + colBase] = (columns[off + y] & 0xFF) << 4;
                }
                off += 128;
                for (int y = 0; y < HEIGHT; y += 2) {
                    int n = columns[off + (y >> 1)] & 0xFF;
                    blocks[y * 256 + colBase] |= n & 0x0F;
                    blocks[(y + 1) * 256 + colBase] |= (n >> 4) & 0x0F;
                }
                off += 64 + 64 + 64;
            }
        }
        return blocks;
    }

    public static String compressB64(byte[] data) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (DeflaterOutputStream dos = new DeflaterOutputStream(bos)) {
            dos.write(data);
        }
        return Base64.getEncoder().encodeToString(bos.toByteArray());
    }

    public static byte[] decompressB64(String b64) throws IOException {
        byte[] raw = Base64.getDecoder().decode(b64);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(raw))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = iis.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }
}
