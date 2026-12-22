package net.bridge;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Java 版 1.14 协议连接。
 *
 * 负责：TCP 连接、VarInt 长度前缀的包帧、SetCompression 之后的 zlib 压缩收发。
 */
public final class JavaConnection {

    /** 协议状态：握手 / 登录 / 游戏 */
    public enum State { HANDSHAKING, LOGIN, PLAY }

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;

    private int compressionThreshold = -1;
    private State state = State.HANDSHAKING;

    public JavaConnection(String host, int port, int timeoutMs) throws IOException {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), timeoutMs);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(0);
        in = new DataInputStream(socket.getInputStream());
        out = socket.getOutputStream();
    }

    public State state() {
        return state;
    }

    public void setState(State s) {
        this.state = s;
    }

    public boolean isClosed() {
        return socket.isClosed();
    }

    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // 关闭失败无需处理
        }
    }

    // ------------------------------------------------------------------
    // 读
    // ------------------------------------------------------------------

    /** 读取一个包，返回包体（不含包 ID）。 */
    public PacketBuffer readPacket() throws IOException {
        int length = readVarInt();
        if (length < 0 || length > 32 * 1024 * 1024) {
            throw new IOException("非法的包长度: " + length);
        }
        byte[] payload = new byte[length];
        in.readFully(payload);
        if (compressionThreshold >= 0 && length > 0) {
            PacketBuffer raw = new PacketBuffer(payload);
            int uncompressed = raw.readVarInt();
            if (uncompressed == 0) {
                // 未压缩：直接是原始数据
                return raw;
            }
            byte[] deflated = raw.readBytes(raw.readableBytes());
            byte[] plain = inflate(deflated, uncompressed);
            return new PacketBuffer(plain);
        }
        return new PacketBuffer(payload);
    }

    private static byte[] inflate(byte[] data, int expected) throws IOException {
        Inflater inf = new Inflater();
        inf.setInput(data);
        byte[] out = new byte[expected];
        int off = 0;
        try {
            while (off < expected && !inf.finished()) {
                int n = inf.inflate(out, off, expected - off);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) {
                        break;
                    }
                }
                off += n;
            }
        } catch (DataFormatException e) {
            throw new IOException("解压失败", e);
        } finally {
            inf.end();
        }
        if (off != expected) {
            byte[] exact = new byte[off];
            System.arraycopy(out, 0, exact, 0, off);
            return exact;
        }
        return out;
    }

    private int readVarInt() throws IOException {
        int result = 0;
        int bytes = 0;
        int value;
        do {
            value = in.readUnsignedByte();
            result |= (value & 0x7F) << (bytes++ * 7);
            if (bytes > 5) {
                throw new IOException("VarInt 过长");
            }
        } while ((value & 0x80) != 0);
        return result;
    }

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    public void writePacket(int packetId, byte[] body) throws IOException {
        byte[] payload = PacketBuffer.concat(varInt(packetId), body);
        byte[] framed;
        if (compressionThreshold >= 0) {
            byte[] compressed = deflate(payload);
            if (compressed.length + 1 < payload.length) {
                framed = PacketBuffer.concat(varInt(compressed.length), compressed);
            } else {
                framed = PacketBuffer.concat(varInt(0), payload);
            }
        } else {
            framed = payload;
        }
        synchronized (out) {
            out.write(varInt(framed.length));
            out.write(framed);
            out.flush();
        }
    }

    public void setCompressionThreshold(int threshold) {
        this.compressionThreshold = threshold;
    }

    public int compressionThreshold() {
        return compressionThreshold;
    }

    static byte[] varInt(int value) {
        int len = varIntSize(value);
        byte[] out = new byte[len];
        int i = len - 1;
        out[i--] = (byte) value;
        while (i >= 0) {
            out[i--] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        return out;
    }

    static int varIntSize(int value) {
        int size = 1;
        while ((value & ~0x7F) != 0) {
            size++;
            value >>>= 7;
        }
        return size;
    }

    private static byte[] deflate(byte[] data) {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        java.util.zip.Deflater def = new java.util.zip.Deflater();
        def.setInput(data);
        def.finish();
        byte[] buf = new byte[8192];
        while (!def.finished()) {
            int n = def.deflate(buf);
            bos.write(buf, 0, n);
        }
        def.end();
        return bos.toByteArray();
    }

    /** 供子类/测试访问底层流。 */
    protected InputStream inputStream() {
        return in;
    }
}
