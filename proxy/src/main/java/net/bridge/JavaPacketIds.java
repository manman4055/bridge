package net.bridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Java 1.14（协议 393）包 ID 表。
 *
 * 数据来源：tools/extract_java_packets.py 从官方 1.14.4 服务端 jar 的
 * ConnectionProtocol 注册顺序中提取，写入 mappings/java_packets.json。
 * 这里按"官方类简名"查询 ID，例如 clientbound("ClientboundLoginPacket") -> 0x25。
 */
public final class JavaPacketIds {

    private static final Map<String, Integer> CLIENTBOUND = new HashMap<>();
    private static final Map<String, Integer> SERVERBOUND = new HashMap<>();
    private static final Map<String, String[]> WRITES = new HashMap<>();

    private static boolean loaded = false;

    private JavaPacketIds() {
    }

    private static synchronized void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        try (Reader r = new InputStreamReader(
                JavaPacketIds.class.getResourceAsStream("/mappings/java_packets.json"),
                StandardCharsets.UTF_8)) {
            JsonObject root = JsonHolder.parse(r).getAsJsonObject();
            JsonObject packets = root.getAsJsonObject("packets");
            for (Map.Entry<String, JsonElement> e : packets.entrySet()) {
                JsonObject p = e.getValue().getAsJsonObject();
                String official = e.getKey();
                String simple = official.substring(official.lastIndexOf('.') + 1);
                int id = p.get("id").getAsInt();
                String flow = p.get("flow").getAsString();
                if ("CLIENTBOUND".equals(flow)) {
                    CLIENTBOUND.put(simple, id);
                } else {
                    SERVERBOUND.put(simple, id);
                }
                if (p.has("write")) {
                    java.util.List<String> w = new java.util.ArrayList<>();
                    for (JsonElement we : p.getAsJsonArray("write")) {
                        w.add(we.getAsString());
                    }
                    WRITES.put(simple, w.toArray(new String[0]));
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("加载 java_packets.json 失败", e);
        }
    }

    public static int clientbound(String simpleName) {
        load();
        Integer v = CLIENTBOUND.get(simpleName);
        if (v == null) {
            throw new IllegalArgumentException("未知的客户端包: " + simpleName);
        }
        return v;
    }

    public static int serverbound(String simpleName) {
        load();
        Integer v = SERVERBOUND.get(simpleName);
        if (v == null) {
            throw new IllegalArgumentException("未知的服务端包: " + simpleName);
        }
        return v;
    }

    /** 取该包写出时的字段类型序列（来自官方 jar 字节码反推）。 */
    public static String[] writeSequence(String simpleName) {
        load();
        String[] v = WRITES.get(simpleName);
        return v == null ? new String[0] : v;
    }

    /**
     * 自检：确认代码里硬编码的包 ID 与自动提取的权威表一致。
     * 任何一项不符都直接抛错，避免"连上了但解包错位"的静默故障。
     */
    public static void verify() {
        load();
        check("ClientboundLoginPacket", 0x25);
        check("ClientboundLevelChunkPacket", 0x21);
        check("ClientboundKeepAlivePacket", 0x20);
        check("ClientboundAddPlayerPacket", 0x05);
        check("ClientboundAddEntityPacket", 0x00);
        check("ClientboundAddMobPacket", 0x03);
        check("ClientboundMoveEntityPacket", 0x2B);
        check("ClientboundPlayerPositionPacket", 0x35);
        check("ClientboundPlayerInfoPacket", 0x33);
        check("ClientboundSetTimePacket", 0x4E);
        check("ClientboundSetSpawnPositionPacket", 0x4D);
        check("ClientboundRespawnPacket", 0x3A);
        check("ClientboundSetHealthPacket", 0x48);
        check("ClientboundContainerSetContentPacket", 0x14);
        check("ClientboundSetEntityDataPacket", 0x43);
        check("ClientboundChatPacket", 0x0E);
        check("ClientboundDisconnectPacket", 0x1A);
        check("ServerboundAcceptTeleportationPacket", 0x00);
        check("ServerboundKeepAlivePacket", 0x0F);
        check("ServerboundClientInformationPacket", 0x05);
        check("ServerboundMovePlayerPacket", 0x14);
    }

    private static void check(String name, int expected) {
        int actual = CLIENTBOUND.containsKey(name)
                ? CLIENTBOUND.get(name)
                : (SERVERBOUND.containsKey(name) ? SERVERBOUND.get(name) : -1);
        if (actual != expected) {
            throw new IllegalStateException(
                    "包 ID 不一致: " + name + " 代码内=0x" + Integer.toHexString(expected)
                            + " 权威表=0x" + Integer.toHexString(actual));
        }
    }

    /** 最小化的 JSON 读取辅助（避免额外依赖版本差异）。 */
    static final class JsonHolder {
        static JsonObject parse(Reader r) {
            return com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
        }
    }
}
