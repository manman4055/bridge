package net.bridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 NBT 读取器（1.14 网络格式：根节点带空名字）。
 *
 * 用途：解析 Java 1.14 下发的区块高度图、区块实体等 NBT 数据。
 */
public final class Nbt {

    public static final int END = 0;
    public static final int BYTE = 1;
    public static final int SHORT = 2;
    public static final int INT = 3;
    public static final int LONG = 4;
    public static final int FLOAT = 5;
    public static final int DOUBLE = 6;
    public static final int BYTE_ARRAY = 7;
    public static final int STRING = 8;
    public static final int LIST = 9;
    public static final int COMPOUND = 10;
    public static final int INT_ARRAY = 11;
    public static final int LONG_ARRAY = 12;

    private final int type;
    private final Object value;

    private Nbt(int type, Object value) {
        this.type = type;
        this.value = value;
    }

    public int type() {
        return type;
    }

    public Object value() {
        return value;
    }

    public boolean isCompound() {
        return type == COMPOUND;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Nbt> compound() {
        return (Map<String, Nbt>) value;
    }

    public Nbt child(String key) {
        if (type != COMPOUND) {
            return null;
        }
        return compound().get(key);
    }

    public int intValue(int fallback) {
        return (type == INT) ? (Integer) value : fallback;
    }

    public long longValue(long fallback) {
        if (type == LONG) {
            return (Long) value;
        }
        if (type == INT) {
            return (Integer) value;
        }
        return fallback;
    }

    public double doubleValue(double fallback) {
        if (type == DOUBLE) {
            return (Double) value;
        }
        if (type == FLOAT) {
            return (Float) value;
        }
        if (type == INT) {
            return (Integer) value;
        }
        if (type == LONG) {
            return (Long) value;
        }
        return fallback;
    }

    @SuppressWarnings("unchecked")
    public List<Nbt> list() {
        return (List<Nbt>) value;
    }

    // ------------------------------------------------------------------

    /** 读取一个完整的 NBT 根节点。 */
    public static Nbt read(PacketBuffer buf) {
        int type = buf.readUnsignedByte();
        if (type == END) {
            return new Nbt(END, null);
        }
        buf.readModifiedUtf(); // 根节点名（modified UTF，通常为空）
        return readPayload(buf, type);
    }

    private static Nbt readPayload(PacketBuffer buf, int type) {
        switch (type) {
            case BYTE:
                return new Nbt(type, buf.readByte());
            case SHORT:
                return new Nbt(type, (short) buf.readShort());
            case INT:
                return new Nbt(type, buf.readInt());
            case LONG:
                return new Nbt(type, buf.readLong());
            case FLOAT:
                return new Nbt(type, buf.readFloat());
            case DOUBLE:
                return new Nbt(type, buf.readDouble());
            case BYTE_ARRAY: {
                int n = buf.readInt();   // NBT 数组长度是 4 字节 int，不是 VarInt
                return new Nbt(type, buf.readBytes(n));
            }
            case STRING:
                return new Nbt(type, buf.readString());
            case LIST: {
                int itemType = buf.readUnsignedByte();
                int n = buf.readInt();   // NBT 数组长度是 4 字节 int
                List<Nbt> list = new ArrayList<>(Math.min(n, 1024));
                for (int i = 0; i < n; i++) {
                    list.add(readPayload(buf, itemType));
                }
                return new Nbt(type, list);
            }
            case COMPOUND: {
                Map<String, Nbt> map = new LinkedHashMap<>();
                while (true) {
                    int t = buf.readUnsignedByte();
                    if (t == END) {
                        break;
                    }
                    String name = buf.readModifiedUtf();
                    map.put(name, readPayload(buf, t));
                }
                return new Nbt(type, map);
            }
            case INT_ARRAY: {
                int n = buf.readInt();
                int[] arr = new int[n];
                for (int i = 0; i < n; i++) {
                    arr[i] = buf.readInt();
                }
                return new Nbt(type, arr);
            }
            case LONG_ARRAY: {
                int n = buf.readInt();
                long[] arr = new long[n];
                for (int i = 0; i < n; i++) {
                    arr[i] = buf.readLong();
                }
                return new Nbt(type, arr);
            }
            default:
                throw new IllegalStateException("未知 NBT 类型: " + type);
        }
    }

    @Override
    public String toString() {
        return "Nbt(" + type + ", " + value + ")";
    }
}
