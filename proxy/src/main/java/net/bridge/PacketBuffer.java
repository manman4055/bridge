package net.bridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Java 版 1.14 协议的数据缓冲区（对应 Mojang 的 FriendlyByteBuf）。
 *
 * 支持 VarInt / String / UUID / NBT / BlockPos / 数组等 1.14 用到的全部基础类型，
 * 既可读（从 Java 服务端收包）也可写（向 Java 服务端发包）。
 */
public final class PacketBuffer {

    private byte[] data;
    private int pos;
    private int limit;

    public PacketBuffer(byte[] data) {
        this(data, 0, data.length);
    }

    public PacketBuffer(byte[] data, int offset, int length) {
        this.data = data;
        this.pos = offset;
        this.limit = offset + length;
    }

    public static PacketBuffer allocate(int capacity) {
        return new PacketBuffer(new byte[capacity]);
    }

    public int readableBytes() {
        return limit - pos;
    }

    public int position() {
        return pos;
    }

    public void position(int p) {
        this.pos = p;
    }

    public byte[] backingArray() {
        return data;
    }

    public byte[] readBytes(int n) {
        check(n);
        byte[] out = new byte[n];
        System.arraycopy(data, pos, out, 0, n);
        pos += n;
        return out;
    }

    public void skip(int n) {
        check(n);
        pos += n;
    }

    public byte readByte() {
        check(1);
        return data[pos++];
    }

    public int readUnsignedByte() {
        check(1);
        return data[pos++] & 0xFF;
    }

    public boolean readBoolean() {
        return readUnsignedByte() != 0;
    }

    public short readShort() {
        check(2);
        int v = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
        pos += 2;
        return (short) v;
    }

    public int readUnsignedShort() {
        return readShort() & 0xFFFF;
    }

    public int readInt() {
        check(4);
        int v = ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
                | ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
        pos += 4;
        return v;
    }

    public long readLong() {
        check(8);
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (data[pos + i] & 0xFFL);
        }
        pos += 8;
        return v;
    }

    public float readFloat() {
        return Float.intBitsToFloat(readInt());
    }

    public double readDouble() {
        return Double.longBitsToDouble(readLong());
    }

    /** 1.14 的 VarInt：最多 5 字节，32 位有符号。 */
    public int readVarInt() {
        int result = 0;
        int bytes = 0;
        int value;
        do {
            value = readUnsignedByte();
            result |= (value & 0x7F) << (bytes++ * 7);
            if (bytes > 5) {
                throw new IllegalStateException("VarInt 过长");
            }
        } while ((value & 0x80) != 0);
        return result;
    }

    public int readVarIntSize() {
        int bytes = 1;
        int value;
        do {
            value = readUnsignedByte();
            if ((value & 0x80) != 0) {
                bytes++;
            }
        } while ((value & 0x80) != 0);
        return bytes;
    }

    /** 以 VarInt 长度前缀的 UTF-8 字符串。maxLen 为 0 表示不限制。 */
    public String readString(int maxLen) {
        int len = readVarInt();
        if (maxLen > 0 && len > maxLen * 4) {
            throw new IllegalStateException("字符串过长: " + len);
        }
        check(len);
        String s = new String(data, pos, len, StandardCharsets.UTF_8);
        pos += len;
        return s;
    }

    /**
     * NBT 专用的名字读取：2 字节长度 + modified UTF-8（Java DataInput.readUTF 格式）。
     * 注意这与网络层的 VarInt 长度前缀字符串是两种不同格式，混用会导致整体错位。
     */
    public String readModifiedUtf() {
        int len = readUnsignedShort();
        check(len);
        try {
            java.io.DataInputStream dis = new java.io.DataInputStream(
                    new ByteArrayInputStream(data, pos - 2, len + 2));
            String s = dis.readUTF();
            pos += len;
            return s;
        } catch (IOException e) {
            throw new IllegalStateException("读取 NBT 名字失败", e);
        }
    }

    /** NBT 名字写入：2 字节长度 + modified UTF-8。 */
    public void writeModifiedUtf(String s) {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream dos = new java.io.DataOutputStream(bos);
            dos.writeUTF(s);
            dos.flush();
            byte[] b = bos.toByteArray();
            ensure(b.length);
            System.arraycopy(b, 0, data, pos, b.length);
            pos += b.length;
        } catch (IOException e) {
            throw new IllegalStateException("写入 NBT 名字失败", e);
        }
    }

    public String readString() {
        return readString(0);
    }

    public UUID readUUID() {
        return new UUID(readLong(), readLong());
    }

    /** BlockPos：64 位打包（26 位 X / 12 位 Y / 26 位 Z）。 */
    public long readBlockPos() {
        return readLong();
    }

    public static long blockPos(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (y & 0xFFF) << 26) | (z & 0x3FFFFFFL);
    }

    public static int posX(long pos) {
        return (int) (pos >> 38);
    }

    public static int posY(long pos) {
        return (int) (pos << 26 >> 52);
    }

    public static int posZ(long pos) {
        return (int) (pos << 38 >> 38);
    }

    /** 读 NBT（网络压缩格式：根节点名 + 类型 + 负载），返回可跳过/可查询的结构。 */
    public Nbt readNbt() {
        return Nbt.read(this);
    }

    public void skipNbt() {
        Nbt.read(this);
    }

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    public void writeByte(int v) {
        ensure(1);
        data[pos++] = (byte) v;
    }

    public void writeBoolean(boolean v) {
        writeByte(v ? 1 : 0);
    }

    public void writeShort(int v) {
        ensure(2);
        data[pos++] = (byte) (v >>> 8);
        data[pos++] = (byte) v;
    }

    public void writeInt(int v) {
        ensure(4);
        data[pos++] = (byte) (v >>> 24);
        data[pos++] = (byte) (v >>> 16);
        data[pos++] = (byte) (v >>> 8);
        data[pos++] = (byte) v;
    }

    public void writeLong(long v) {
        ensure(8);
        for (int i = 7; i >= 0; i--) {
            data[pos++] = (byte) (v >>> (i * 8));
        }
    }

    public void writeFloat(float v) {
        writeInt(Float.floatToIntBits(v));
    }

    public void writeDouble(double v) {
        writeLong(Double.doubleToLongBits(v));
    }

    public void writeVarInt(int v) {
        while (true) {
            if ((v & ~0x7F) == 0) {
                writeByte(v);
                return;
            }
            writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
    }

    public void writeString(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeVarInt(b.length);
        ensure(b.length);
        System.arraycopy(b, 0, data, pos, b.length);
        pos += b.length;
    }

    public void writeUUID(UUID uuid) {
        writeLong(uuid.getMostSignificantBits());
        writeLong(uuid.getLeastSignificantBits());
    }

    public void writeBlockPos(long pos) {
        writeLong(pos);
    }

    public void writeBytes(byte[] b) {
        writeVarInt(b.length);
        ensure(b.length);
        System.arraycopy(b, 0, data, pos, b.length);
        pos += b.length;
    }

    // ------------------------------------------------------------------

    private void check(int n) {
        if (pos + n > limit) {
            throw new IndexOutOfBoundsException(
                    "缓冲区越界: 需要 " + n + " 字节, 剩余 " + readableBytes());
        }
    }

    private void ensure(int n) {
        if (pos + n > data.length) {
            byte[] nd = new byte[Math.max(data.length * 2, pos + n)];
            System.arraycopy(data, 0, nd, 0, pos);
            data = nd;
        }
    }

    /** 拷贝出 [pos, limit) 的内容。 */
    public byte[] toByteArray() {
        byte[] out = new byte[readableBytes()];
        System.arraycopy(data, pos, out, 0, out.length);
        return out;
    }

    /** 拷贝出已写入的部分 [0, pos)——用于把刚构造好的包体取出来发送。 */
    public byte[] writtenBytes() {
        byte[] out = new byte[pos];
        System.arraycopy(data, 0, out, 0, pos);
        return out;
    }

    /** 十六进制转储（调试用），不改变读指针。 */
    public String hex(int n) {
        int len = Math.min(n, readableBytes());
        StringBuilder sb = new StringBuilder(len * 3);
        for (int i = 0; i < len; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(String.format("%02x", data[pos + i]));
        }
        return sb.toString();
    }

    /** 供压缩流使用的输出缓冲。 */
    public static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    public ByteArrayInputStream stream() {
        return new ByteArrayInputStream(data, pos, readableBytes());
    }

    public ByteArrayOutputStream output() {
        return new ByteArrayOutputStream();
    }
}
