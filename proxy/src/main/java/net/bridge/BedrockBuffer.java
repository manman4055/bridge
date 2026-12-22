package net.bridge;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** RakNet 层用的小端/大端混合字节缓冲（与 Bedrock 0.14.3 协议一致）。 */
public final class BedrockBuffer {

    private byte[] data;
    private int pos;

    public BedrockBuffer(byte[] data) {
        this.data = data;
        this.pos = 0;
    }

    public BedrockBuffer(int capacity) {
        this.data = new byte[capacity];
        this.pos = 0;
    }

    public int position() { return pos; }
    public int remaining() { return data.length - pos; }
    public void skip(int n) { pos += n; }

    public int readUnsignedByte() { return data[pos++] & 0xFF; }
    public int readUnsignedShortLE() { return readUnsignedByte() | (readUnsignedByte() << 8); }
    public int readUnsignedShortBE() { return (readUnsignedByte() << 8) | readUnsignedByte(); }
    public int readIntLE() {
        return readUnsignedByte() | (readUnsignedByte() << 8)
                | (readUnsignedByte() << 16) | (readUnsignedByte() << 24);
    }
    public long readLongLE() {
        long v = 0;
        for (int i = 0; i < 8; i++) v |= (long) readUnsignedByte() << (8 * i);
        return v;
    }
    public long readLongLE(int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) v |= (long) (data[off + i] & 0xFFL) << (8 * i);
        return v;
    }
    public int readLTriad() {
        return readUnsignedByte() | (readUnsignedByte() << 8) | (readUnsignedByte() << 16);
    }
    public byte[] readBytes(int n) {
        byte[] out = Arrays.copyOfRange(data, pos, Math.min(data.length, pos + n));
        pos += n;
        return out;
    }
    public byte[] readRemaining() {
        return readBytes(remaining());
    }
    public String readString() {
        int len = readUnsignedShortLE();
        String s = new String(data, pos, len, StandardCharsets.UTF_8);
        pos += len;
        return s;
    }

    public void writeByte(int v) { ensure(1); data[pos++] = (byte) v; }
    public void writeBytes(byte[] b) { ensure(b.length); System.arraycopy(b, 0, data, pos, b.length); pos += b.length; }
    public void writeShortLE(int v) { writeByte(v); writeByte(v >> 8); }
    public void writeShortBE(int v) { writeByte(v >> 8); writeByte(v); }
    public void writeIntLE(int v) {
        writeByte(v); writeByte(v >> 8); writeByte(v >> 16); writeByte(v >> 24);
    }
    public void writeLongLE(long v) {
        for (int i = 0; i < 8; i++) writeByte((int) (v >>> (8 * i)));
    }
    public void writeLTriad(int v) {
        writeByte(v); writeByte(v >> 8); writeByte(v >> 16);
    }
    public void writeString(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeShortLE(b.length);
        writeBytes(b);
    }

    public byte[] toByteArray() {
        return Arrays.copyOf(data, pos);
    }

    private void ensure(int extra) {
        if (pos + extra <= data.length) return;
        int size = Math.max(data.length * 2, pos + extra + 64);
        data = Arrays.copyOf(data, size);
    }
}
