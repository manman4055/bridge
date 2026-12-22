package net.bridge;

import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.utils.BinaryStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Bedrock 0.14.3 包的封装工具：直接复用 Nukkit-0.14.3.jar 中的 DataPacket 编解码实现，
 * 保证与 0.14.3 客户端逐字节兼容。
 */
public final class BedrockPackets {

    private BedrockPackets() {}

    /** 将 Nukkit 包编码为 RakNet 上层帧：[pid(byte)][body] */
    public static byte[] frame(DataPacket pk) {
        pk.encode();
        byte[] body = pk.getBuffer();
        byte[] out = new byte[1 + body.length];
        out[0] = pk.pid();
        System.arraycopy(body, 0, out, 1, body.length);
        return out;
    }

    /** 将 RakNet 上层帧解码为 Nukkit 包对象 */
    public static <T extends DataPacket> T decode(byte[] frame, java.util.function.Supplier<T> factory) {
        T pk = factory.get();
        if (frame.length > 1) {
            pk.setBuffer(Arrays.copyOfRange(frame, 1, frame.length));
            pk.decode();
        }
        return pk;
    }

    /** 把多个上层帧打包成 BatchPacket 帧 */
    public static byte[] batch(List<byte[]> frames) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (byte[] f : frames) {
            byte[] len = new byte[4];
            len[0] = (byte) f.length;
            len[1] = (byte) (f.length >> 8);
            len[2] = (byte) (f.length >> 16);
            len[3] = (byte) (f.length >> 24);
            raw.write(len, 0, 4);
            raw.write(f, 0, f.length);
        }
        byte[] deflated = deflate(raw.toByteArray(), 6);
        byte[] len = new byte[4];
        len[0] = (byte) deflated.length;
        len[1] = (byte) (deflated.length >> 8);
        len[2] = (byte) (deflated.length >> 16);
        len[3] = (byte) (deflated.length >> 24);
        byte[] out = new byte[5 + deflated.length];
        out[0] = (byte) BedrockProtocol.BATCH_PACKET;
        System.arraycopy(len, 0, out, 1, 4);
        System.arraycopy(deflated, 0, out, 5, deflated.length);
        return out;
    }

    /** 解包 BatchPacket 帧，返回内部每个上层帧 */
    public static java.util.List<byte[]> unbatch(byte[] frame) {
        java.util.List<byte[]> out = new java.util.ArrayList<>();
        if (frame.length < 9) return out;
        byte[] inflated = inflate(Arrays.copyOfRange(frame, 5, frame.length), 64 * 1024 * 1024);
        int pos = 0;
        while (pos + 4 <= inflated.length) {
            int len = (inflated[pos] & 0xFF) | ((inflated[pos + 1] & 0xFF) << 8)
                    | ((inflated[pos + 2] & 0xFF) << 16) | ((inflated[pos + 3] & 0xFF) << 24);
            pos += 4;
            if (len < 0 || pos + len > inflated.length) break;
            out.add(Arrays.copyOfRange(inflated, pos, pos + len));
            pos += len;
        }
        return out;
    }

    public static byte[] deflate(byte[] data, int level) {
        Deflater def = new Deflater(level);
        def.setInput(data);
        def.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        byte[] buf = new byte[8192];
        while (!def.finished()) {
            int n = def.deflate(buf);
            if (n <= 0) break;
            out.write(buf, 0, n);
        }
        def.end();
        return out.toByteArray();
    }

    public static byte[] inflate(byte[] data, int limit) {
        Inflater inf = new Inflater();
        inf.setInput(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n <= 0) break;
                out.write(buf, 0, n);
                if (out.size() > limit) break;
            }
        } catch (Exception ignored) {
        } finally {
            inf.end();
        }
        return out.toByteArray();
    }

    /** 从 LoginPacket 原始帧中安全提取用户名与协议号（皮肤解析失败也不影响登录） */
    public static String[] parseLoginHeader(byte[] frame) {
        if (frame.length < 2) return null;
        BinaryStream bs = new BinaryStream();
        bs.setBuffer(Arrays.copyOfRange(frame, 1, frame.length));
        try {
            String username = bs.getString();
            int protocol1 = bs.getInt();
            int protocol2 = bs.getInt();
            long clientId = bs.getLong();
            java.util.UUID uuid = bs.getUUID();
            String serverAddress = bs.getString();
            return new String[]{username, String.valueOf(protocol1), String.valueOf(protocol2),
                    String.valueOf(clientId), uuid.toString(), serverAddress};
        } catch (Throwable t) {
            return null;
        }
    }

    /** 生成一个合法的 0.14.3 默认皮肤（64x64 透明纯色） */
    public static cn.nukkit.entity.data.Skin defaultSkin(String name) {
        byte[] data = new byte[cn.nukkit.entity.data.Skin.SINGLE_SKIN_SIZE];
        for (int i = 0; i < data.length; i += 4) {
            data[i] = (byte) 40; data[i + 1] = (byte) 80; data[i + 2] = (byte) 160; data[i + 3] = (byte) 0xFF;
        }
        return new cn.nukkit.entity.data.Skin(data);
    }
}
