package net.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Java 1.14 客户端会话：握手 → 登录 → 进入 PLAY，并把服务端下行包翻译成事件。
 *
 * 这是"桥"的两端之一：下游连的是官方 Java 1.14.4 服务端，
 * 上行把区块/实体/背包等状态交给转发器，转发器再编码成 Bedrock 包发给手机客户端。
 */
public final class JavaGameClient {

    /** 实体（Java 侧 entityId -> 状态）。 */
    public static final class Entity {
        public int id;
        public UUID uuid;
        public double x, y, z;
        public float yaw, pitch;
        public String type = "";
        public boolean player;
        public String name = "";
        public boolean onGround = true;
    }

    /** 玩家列表条目。 */
    public static final class PlayerEntry {
        public UUID uuid;
        public String name = "";
        public int entityId;
        public boolean listed;
    }

    /** 区块数据（1.14 原始格式，转换层使用）。 */
    public static final class Chunk {
        public int chunkX, chunkZ;
        public boolean fullChunk;
        public int bitmask;
        public byte[] data = new byte[0];
        public int blockEntityCount;
        public net.bridge.Nbt heightmaps;
    }

    /** 收到包时的回调。 */
    public interface Handler {
        void onJoinGame(int entityId, int dimension, double x, double y, double z,
                        String worldName, int difficulty);

        void onChunk(Chunk chunk);

        void onEntity(Entity entity);

        void onEntityRemove(int entityId);

        void onEntityMove(int entityId, double dx, double dy, double dz, boolean onGround);

        void onPlayerInfo(PlayerEntry entry, boolean remove);

        void onPosition(double x, double y, double z, float yaw, float pitch, int teleportId);

        void onTime(long worldAge, long timeOfDay);

        void onSpawnPosition(int x, int y, int z);

        void onChat(String message);

        void onDisconnect(String reason);

        void onUnknown(int packetId, PacketBuffer buf);
    }

    /** 调试开关：打印关键包的原始字节。 */
    public static boolean debug = false;

    private final JavaConnection conn;
    private final String username;
    private final Handler handler;

    private int entityId = -1;
    private int dimension = 0;
    private double x, y, z;
    private float yaw, pitch;
    private int teleportId = 0;

    public final Map<Integer, Entity> entities = new LinkedHashMap<>();
    public final Map<UUID, PlayerEntry> players = new LinkedHashMap<>();

    public JavaGameClient(String host, int port, String username, Handler handler)
            throws IOException {
        this.conn = new JavaConnection(host, port, 10000);
        this.username = username;
        this.handler = handler;
    }

    public JavaConnection connection() {
        return conn;
    }

    public int entityId() {
        return entityId;
    }

    public double x() {
        return x;
    }

    public double y() {
        return y;
    }

    public double z() {
        return z;
    }

    public float yaw() {
        return yaw;
    }

    public float pitch() {
        return pitch;
    }

    public int dimension() {
        return dimension;
    }

    // ------------------------------------------------------------------
    // 登录
    // ------------------------------------------------------------------

    /** 执行握手 + 登录，成功后进入 PLAY 状态。 */
    public void login() throws IOException {
        conn.setState(JavaConnection.State.HANDSHAKING);
        PacketBuffer hs = new PacketBuffer(new byte[64]);
        hs.writeVarInt(JavaProtocol114.PROTOCOL_VERSION);
        hs.writeString("127.0.0.1");
        hs.writeShort(25565);
        hs.writeVarInt(2); // next state = LOGIN
        conn.writePacket(0x00, hs.writtenBytes());

        conn.setState(JavaConnection.State.LOGIN);
        PacketBuffer start = new PacketBuffer(new byte[64]);
        start.writeString(username);
        conn.writePacket(0x00, start.writtenBytes());

        // 登录阶段：等待 SetCompression / LoginSuccess
        while (true) {
            PacketBuffer pkt = conn.readPacket();
            int id = pkt.readVarInt();
            if (id == 0x03) {
                // ClientboundLoginCompressionPacket
                int threshold = pkt.readVarInt();
                conn.setCompressionThreshold(threshold);
            } else if (id == 0x02) {
                // ClientboundGameProfilePacket：uuid, username
                String uuid = pkt.readString(36);
                String name = pkt.readString(16);
                conn.setState(JavaConnection.State.PLAY);
                onLoginSuccess(uuid, name);
                return;
            } else if (id == 0x01) {
                // 加密请求：离线模式下不该出现
                throw new IOException("服务端要求加密认证（在线模式），当前仅支持离线模式");
            } else if (id == 0x00) {
                throw new IOException("服务端拒绝登录: " + pkt.readString(0));
            } else {
                // 其它包忽略
            }
        }
    }

    private void onLoginSuccess(String uuid, String name) {
        // 注意：这里不主动发 ClientInformation —— 1.14.4 的该包字段数与常见实现不一致，
        // 少一个字段就会让服务端后续解码整体错位（表现为 "Bad packet id"）。
        // 服务端并不强制要求它。
    }

    // ------------------------------------------------------------------
    // 主循环
    // ------------------------------------------------------------------

    /** 读取并处理一个包；返回 false 表示连接已断开。 */
    public boolean tick() throws IOException {
        PacketBuffer pkt;
        try {
            pkt = conn.readPacket();
        } catch (IOException e) {
            handler.onDisconnect("读取失败: " + e.getMessage());
            return false;
        }
        if (pkt.readableBytes() == 0) {
            return true;
        }
        int id = pkt.readVarInt();
        try {
            handlePlay(id, pkt);
        } catch (RuntimeException e) {
            handler.onUnknown(id, pkt);
        }
        return true;
    }

    private void handlePlay(int id, PacketBuffer pkt) throws IOException {
        switch (id) {
            case 0x25: { // JoinGame (1.14.4: playerId, gameType, dimension, maxPlayers, levelType, chunkRadius, reducedDebugInfo)
                if (debug) {
                    System.out.println("[JoinGame raw] " + pkt.hex(48));
                }
                entityId = pkt.readInt();
                int gameType = pkt.readUnsignedByte();
                dimension = pkt.readInt();
                int maxPlayers = pkt.readUnsignedByte();
                String levelType = pkt.readString(0);
                int chunkRadius = pkt.readVarInt();
                boolean reducedDebug = pkt.readBoolean();
                handler.onJoinGame(entityId, dimension, x, y, z, levelType, chunkRadius);
                break;
            }
            case 0x21: { // LevelChunk
                if (debug) {
                    System.out.println("[Chunk raw] " + pkt.hex(90));
                }
                Chunk c = new Chunk();
                c.chunkX = pkt.readInt();
                c.chunkZ = pkt.readInt();
                c.fullChunk = pkt.readBoolean();
                c.bitmask = pkt.readVarInt();
                // 1.14.4 顺序：x, z, fullChunk, availableSections, heightmaps(NBT),
                //             chunkData长度+数据, 方块实体数量+NBT数组
                c.heightmaps = pkt.readNbt();
                int len = pkt.readVarInt();
                c.data = pkt.readBytes(len);
                c.blockEntityCount = pkt.readVarInt();
                for (int i = 0; i < c.blockEntityCount; i++) {
                    pkt.readNbt();
                }
                handler.onChunk(c);
                break;
            }
            case 0x05: { // AddPlayer
                Entity e = new Entity();
                e.player = true;
                e.id = pkt.readVarInt();
                e.uuid = pkt.readUUID();
                e.x = pkt.readDouble();
                e.y = pkt.readDouble();
                e.z = pkt.readDouble();
                pkt.readByte(); // yaw
                pkt.readByte(); // pitch
                entities.put(e.id, e);
                handler.onEntity(e);
                break;
            }
            case 0x00: { // AddEntity
                Entity e = new Entity();
                e.id = pkt.readVarInt();
                e.uuid = pkt.readUUID();
                pkt.readVarInt(); // type
                e.x = pkt.readDouble();
                e.y = pkt.readDouble();
                e.z = pkt.readDouble();
                pkt.readByte(); // yaw
                pkt.readByte(); // pitch
                entities.put(e.id, e);
                handler.onEntity(e);
                break;
            }
            case 0x03: { // AddMob
                Entity e = new Entity();
                e.id = pkt.readVarInt();
                e.uuid = pkt.readUUID();
                pkt.readVarInt(); // type
                e.x = pkt.readDouble();
                e.y = pkt.readDouble();
                e.z = pkt.readDouble();
                pkt.readByte(); // yaw
                pkt.readByte(); // pitch
                entities.put(e.id, e);
                handler.onEntity(e);
                break;
            }
            case 0x2B: { // MoveEntity
                int eid = pkt.readVarInt();
                int dx = pkt.readByte();
                int dy = pkt.readByte();
                int dz = pkt.readByte();
                boolean onGround = pkt.readBoolean();
                Entity e = entities.get(eid);
                if (e != null) {
                    e.x += dx / 4096.0;
                    e.y += dy / 4096.0;
                    e.z += dz / 4096.0;
                    e.onGround = onGround;
                    handler.onEntityMove(eid, dx / 4096.0, dy / 4096.0, dz / 4096.0, onGround);
                }
                break;
            }
            case 0x35: { // PlayerPosition
                double nx = pkt.readDouble();
                double ny = pkt.readDouble();
                double nz = pkt.readDouble();
                float nyaw = pkt.readFloat();
                float npitch = pkt.readFloat();
                pkt.readByte(); // flags
                teleportId = pkt.readVarInt();
                x = nx;
                y = ny;
                z = nz;
                yaw = nyaw;
                pitch = npitch;
                handler.onPosition(nx, ny, nz, nyaw, npitch, teleportId);
                sendTeleportConfirm();
                break;
            }
            case 0x20: { // KeepAlive
                long keepAlive = pkt.readLong();
                PacketBuffer out = new PacketBuffer(new byte[8]);
                out.writeLong(keepAlive);
                conn.writePacket(0x0F, out.writtenBytes());
                break;
            }
            case 0x33: { // PlayerInfo
                int actions = pkt.readVarInt();
                int count = pkt.readVarInt();
                for (int i = 0; i < count; i++) {
                    PlayerEntry pe = new PlayerEntry();
                    pe.uuid = pkt.readUUID();
                    if ((actions & 0x01) != 0) {
                        pe.name = pkt.readString(16);
                    }
                    if ((actions & 0x02) != 0) {
                        pe.listed = true;
                    }
                    if ((actions & 0x04) != 0) {
                        pkt.readVarInt(); // gamemode
                    }
                    if ((actions & 0x08) != 0) {
                        pkt.readVarInt(); // ping
                    }
                    if ((actions & 0x10) != 0) {
                        pkt.readBoolean();
                    }
                    players.put(pe.uuid, pe);
                    handler.onPlayerInfo(pe, (actions & 0x02) == 0);
                }
                break;
            }
            case 0x4E: { // SetTime
                long worldAge = pkt.readLong();
                long timeOfDay = pkt.readLong();
                handler.onTime(worldAge, timeOfDay);
                break;
            }
            case 0x4D: { // SetSpawnPosition
                long pos = pkt.readBlockPos();
                handler.onSpawnPosition(PacketBuffer.posX(pos), PacketBuffer.posY(pos),
                        PacketBuffer.posZ(pos));
                break;
            }
            case 0x0E: { // Chat
                handler.onChat(pkt.readString(0));
                break;
            }
            case 0x1A: { // Disconnect
                handler.onDisconnect(pkt.readString(0));
                break;
            }
            default:
                if (debug) {
                    System.out.println("[raw 0x" + Integer.toHexString(id) + "] " + pkt.hex(20));
                }
                handler.onUnknown(id, pkt);
                break;
        }
    }

    private void sendTeleportConfirm() throws IOException {
        PacketBuffer out = new PacketBuffer(new byte[8]);
        out.writeVarInt(teleportId);
        conn.writePacket(0x00, out.writtenBytes());
        // 再回一个位置确认（OnGround）
        PacketBuffer pos = new PacketBuffer(new byte[1]);
        pos.writeByte(0);
        conn.writePacket(0x14, pos.writtenBytes());
    }

    /** 主动向 Java 服务端发送移动（转发 Bedrock 客户端的移动时用）。 */
    public void sendMove(double nx, double ny, double nz, float nyaw, float npitch,
                         boolean onGround) throws IOException {
        PacketBuffer out = new PacketBuffer(new byte[32]);
        out.writeDouble(nx);
        out.writeDouble(ny);
        out.writeDouble(nz);
        out.writeFloat(nyaw);
        out.writeFloat(npitch);
        conn.writePacket(0x12, out.writtenBytes());
        PacketBuffer g = new PacketBuffer(new byte[1]);
        g.writeByte(onGround ? 0 : 1);
        conn.writePacket(0x14, g.writtenBytes());
    }

    public List<Entity> entityList() {
        return new ArrayList<>(entities.values());
    }
}
