package net.bridge.sync;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** 服务端 ↔ 服务端 同步消息（UTF-8 JSON 行协议） */
public final class SyncMessage {

    public static final int VERSION = 1;

    private SyncMessage() {}

    public static JsonObject parse(String line) {
        try {
            return new JsonParser().parse(line).getAsJsonObject();
        } catch (Exception e) {
            return null;
        }
    }

    public static String t(JsonObject o) {
        return o.has("t") ? o.get("t").getAsString() : "";
    }

    public static JsonObject hello(String side) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "HELLO");
        o.addProperty("side", side);
        o.addProperty("version", VERSION);
        return o;
    }

    public static JsonObject ping() {
        JsonObject o = new JsonObject();
        o.addProperty("t", "PING");
        return o;
    }

    public static JsonObject pong() {
        JsonObject o = new JsonObject();
        o.addProperty("t", "PONG");
        return o;
    }

    public static JsonObject playerJoin(String id, String name, double x, double y, double z,
                                        float yaw, float pitch, float health) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "PLAYER_JOIN");
        o.addProperty("id", id);
        o.addProperty("name", name);
        addPos(o, x, y, z, yaw, pitch);
        o.addProperty("health", health);
        return o;
    }

    public static JsonObject playerQuit(String id) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "PLAYER_QUIT");
        o.addProperty("id", id);
        return o;
    }

    public static JsonObject playerMove(String id, double x, double y, double z, float yaw, float pitch) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "PLAYER_MOVE");
        o.addProperty("id", id);
        addPos(o, x, y, z, yaw, pitch);
        return o;
    }

    public static JsonObject chat(String name, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "CHAT");
        o.addProperty("name", name);
        o.addProperty("msg", message);
        return o;
    }

    /** 玩家死亡播报（双向）：text 为本端已格式化的死亡消息，对端原样广播 */
    public static JsonObject death(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "DEATH");
        o.addProperty("text", text);
        return o;
    }

    /** 重生点同步（Java → Nukkit）：对端把主世界出生点设为同一位置 */
    public static JsonObject spawnPoint(double x, double y, double z) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "SPAWN");
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("z", z);
        return o;
    }

    /** 管理员配置同步（Nukkit → Java）：对端 /admin 使用同一开关与密码 */
    public static JsonObject adminCfg(boolean enabled, String password) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "ADMIN_CFG");
        o.addProperty("enabled", enabled);
        o.addProperty("password", password);
        return o;
    }

    /** type 为 Java 实体类型名（如 minecraft:zombie）；key 全局唯一，形如 java:123 */
    public static JsonObject entitySpawn(String key, String type, double x, double y, double z,
                                         float yaw, float pitch, float health, String customName) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "ENTITY_SPAWN");
        o.addProperty("key", key);
        o.addProperty("type", type);
        addPos(o, x, y, z, yaw, pitch);
        o.addProperty("health", health);
        if (customName != null) o.addProperty("name", customName);
        return o;
    }

    public static JsonObject entityMove(String key, double x, double y, double z, float yaw, float pitch) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "ENTITY_MOVE");
        o.addProperty("key", key);
        addPos(o, x, y, z, yaw, pitch);
        return o;
    }

    public static JsonObject entityDespawn(String key) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "ENTITY_DESPAWN");
        o.addProperty("key", key);
        return o;
    }

    /** 清空对端所有生物与掉落物（玩家全部退出时调用） */
    public static JsonObject clearMobs() {
        JsonObject o = new JsonObject();
        o.addProperty("t", "CLEAR_MOBS");
        return o;
    }

    /** 登记一个 0.14 无映射的新版本方块（坐标 + 中文名），挖掉时掉命名物品 */
    public static JsonObject unkBlock(int x, int y, int z, String name) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "UNK_BLOCK");
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("z", z);
        o.addProperty("name", name);
        return o;
    }

    /** state 为 Java 1.14 blockStateId，双方通过 IdMapper 互转 */
    public static JsonObject blockChange(int x, int y, int z, int state, String source) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "BLOCK_CHANGE");
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("z", z);
        o.addProperty("state", state);
        o.addProperty("source", source);
        return o;
    }

    public static JsonObject damage(String targetKey, String byKey, float amount) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "DAMAGE");
        o.addProperty("target", targetKey);
        o.addProperty("by", byKey);
        o.addProperty("amount", amount);
        return o;
    }

    /** 单区块全量方块数据：base64(zlib(16*256*16 个 short 小端 blockStateId)) */
    public static JsonObject chunk(int cx, int cz, String dataB64) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "CHUNK");
        o.addProperty("cx", cx);
        o.addProperty("cz", cz);
        o.addProperty("data", dataB64);
        return o;
    }

    public static JsonObject syncRequest(int radius) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "SYNC_REQUEST");
        o.addProperty("radius", radius);
        return o;
    }

    public static JsonObject syncRequest(int radius, int cx, int cz) {
        JsonObject o = syncRequest(radius);
        o.addProperty("cx", cx);
        o.addProperty("cz", cz);
        return o;
    }

    /** 指定区块坐标的同步请求：让对端把 (cx,cz) 周边地形补推过来。
     *  force=true 无视去重强制重推（进服修坏地形用）；force=false 按对端去重表只推没推过的 */
    public static JsonObject syncRequest(int radius, int cx, int cz, boolean force) {
        JsonObject o = syncRequest(radius, cx, cz);
        o.addProperty("force", force);
        return o;
    }

    // ====================== 维度同步（0=主世界, 1=下界）======================

    /** 给消息打维度标记；0 不写字段，兼容旧对端 */
    public static JsonObject withDim(JsonObject o, int dim) {
        if (dim != 0) o.addProperty("dim", dim);
        return o;
    }

    /** 读取消息维度，缺省 0（主世界） */
    public static int dimOf(JsonObject o) {
        return o.has("dim") ? o.get("dim").getAsInt() : 0;
    }

    /** 基岩玩家踩进传送门 → 请求对端计算目标维度落点（Nukkit → Java）；kind="end" 表示末地门 */
    public static JsonObject dimTravel(String id, int targetDim, double x, double z) {
        return dimTravel(id, targetDim, x, z, null);
    }

    public static JsonObject dimTravel(String id, int targetDim, double x, double z, String kind) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "DIM_TRAVEL");
        o.addProperty("id", id);
        o.addProperty("dim", targetDim);
        o.addProperty("x", x);
        o.addProperty("z", z);
        if (kind != null) o.addProperty("kind", kind);
        return o;
    }

    /** 目标维度落点已就绪（含安全 Y），请传送玩家（Java → Nukkit） */
    public static JsonObject dimReady(String id, int dim, double x, double y, double z) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "DIM_READY");
        o.addProperty("id", id);
        o.addProperty("dim", dim);
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("z", z);
        return o;
    }

    /** 本端真实玩家切换了维度（双向：Java 玩家换维度 → Nukkit 刷新镜像） */
    public static JsonObject playerDim(String id, int dim) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "PLAYER_DIM");
        o.addProperty("id", id);
        o.addProperty("dim", dim);
        return o;
    }

    /** 请求对端重推指定维度的初始地形（握手早于对端世界就绪时补救，Nukkit → Java） */
    public static JsonObject dimSync(int dim) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "DIM_SYNC");
        o.addProperty("dim", dim);
        return o;
    }

    private static void addPos(JsonObject o, double x, double y, double z, float yaw, float pitch) {
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("z", z);
        o.addProperty("yaw", yaw);
        o.addProperty("pitch", pitch);
    }

    public static double d(JsonObject o, String k) { return o.has(k) ? o.get(k).getAsDouble() : 0; }
    public static float f(JsonObject o, String k) { return o.has(k) ? o.get(k).getAsFloat() : 0; }
    public static int i(JsonObject o, String k) { return o.has(k) ? o.get(k).getAsInt() : 0; }
    public static String s(JsonObject o, String k) { return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : ""; }
}
