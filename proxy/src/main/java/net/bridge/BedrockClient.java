package net.bridge;

import cn.nukkit.entity.Attribute;
import cn.nukkit.entity.data.EntityMetadata;
import cn.nukkit.item.Item;
import cn.nukkit.network.protocol.AddEntityPacket;
import cn.nukkit.network.protocol.AddPlayerPacket;
import cn.nukkit.network.protocol.ChunkRadiusUpdatePacket;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.DisconnectPacket;
import cn.nukkit.network.protocol.EntityEventPacket;
import cn.nukkit.network.protocol.FullChunkDataPacket;
import cn.nukkit.network.protocol.InteractPacket;
import cn.nukkit.network.protocol.LoginPacket;
import cn.nukkit.network.protocol.MoveEntityPacket;
import cn.nukkit.network.protocol.MovePlayerPacket;
import cn.nukkit.network.protocol.PlayStatusPacket;
import cn.nukkit.network.protocol.PlayerActionPacket;
import cn.nukkit.network.protocol.RemoveEntityPacket;
import cn.nukkit.network.protocol.RemovePlayerPacket;
import cn.nukkit.network.protocol.SetEntityMotionPacket;
import cn.nukkit.network.protocol.SetSpawnPositionPacket;
import cn.nukkit.network.protocol.SetTimePacket;
import cn.nukkit.network.protocol.StartGamePacket;
import cn.nukkit.network.protocol.TextPacket;
import cn.nukkit.network.protocol.UpdateAttributesPacket;
import cn.nukkit.network.protocol.UpdateBlockPacket;
import cn.nukkit.network.protocol.UseItemPacket;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单个 Bedrock 0.14.3 客户端会话。
 *
 * <p>每个 Bedrock 玩家对应一个独立的 {@link JavaGameClient}（以同名离线身份登录 Java 1.14.4 服务端）。
 * Java 服务端仍然是唯一权威世界：地形、聊天、方块、PVP、玩家列表全部由它产生，
 * 本类只负责把双端包双向翻译，因此两边天然共享同一世界。
 */
public final class BedrockClient implements JavaGameClient.Handler {

    private static final AtomicLong EID_ALLOC = new AtomicLong(1000);

    private final BridgeServer server;
    private final String addr;
    private String username;
    private UUID uuid;
    private volatile JavaGameClient java;
    private boolean loggedIn;
    private boolean spawned;
    private int chunkRadius = 4;
    private int javaSelfEid = -1;
    private long bedrockSelfEid;

    /** Java entityId → Bedrock eid */
    private final Map<Integer, Long> javaToBedrock = new HashMap<>();
    /** Bedrock eid → Java entityId */
    private final Map<Long, Integer> bedrockToJava = new HashMap<>();
    /** 已发送的区块（避免重复发送） */
    private final Map<Long, Boolean> sentChunks = new LinkedHashMap<>();

    public BedrockClient(BridgeServer server, String addr) {
        this.server = server;
        this.addr = addr;
        this.bedrockSelfEid = EID_ALLOC.incrementAndGet();
        javaToBedrock.put(-1, bedrockSelfEid);
        bedrockToJava.put(bedrockSelfEid, -1);
    }

    public String addr() { return addr; }
    public String username() { return username; }
    public boolean isLoggedIn() { return loggedIn; }

    /** 处理一个已重组好的 Bedrock 上层包 */
    public void handlePacket(byte[] frame) {
        if (frame.length < 1) return;
        // 0.14.3 的包 ID 是有符号 byte（如 LOGIN_PACKET = -113 = 0x8F）
        int pid = (byte) frame[0];
        try {
            if (pid == BedrockProtocol.LOGIN_PACKET) {
                onLogin(frame);
                return;
            }
            if (!loggedIn) return;
            switch (pid) {
                case BedrockProtocol.TEXT_PACKET: {
                    TextPacket pk = BedrockPackets.decode(frame, TextPacket::new);
                    if (pk.type == TextPacket.TYPE_CHAT && pk.message != null
                            && !pk.message.isEmpty() && java != null) {
                        java.sendChat(pk.message);
                    }
                    break;
                }
                case BedrockProtocol.MOVE_PLAYER_PACKET: {
                    MovePlayerPacket pk = BedrockPackets.decode(frame, MovePlayerPacket::new);
                    if (java != null && pk.eid == bedrockSelfEid) {
                        // Bedrock 的 Y 是脚底，Java 的 Y 是视点（约 +1.62）
                        java.sendMove(pk.x, pk.y + 1.62, pk.z, pk.yaw, pk.pitch, pk.onGround);
                    }
                    break;
                }
                case BedrockProtocol.REQUEST_CHUNK_RADIUS_PACKET: {
                    cn.nukkit.network.protocol.RequestChunkRadiusPacket pk =
                            BedrockPackets.decode(frame, cn.nukkit.network.protocol.RequestChunkRadiusPacket::new);
                    chunkRadius = Math.max(1, Math.min(12, pk.radius));
                    send(new ChunkRadiusUpdatePacket(), p -> p.radius = chunkRadius);
                    break;
                }
                case BedrockProtocol.PLAYER_ACTION_PACKET: {
                    PlayerActionPacket pk = BedrockPackets.decode(frame, PlayerActionPacket::new);
                    if (java == null) break;
                    if (pk.action == PlayerActionPacket.ACTION_START_BREAK) {
                        java.sendBlockDig(0, pk.x, pk.y, pk.z, pk.face);
                    } else if (pk.action == PlayerActionPacket.ACTION_STOP_BREAK) {
                        java.sendBlockDig(2, pk.x, pk.y, pk.z, pk.face);
                    } else if (pk.action == PlayerActionPacket.ACTION_ABORT_BREAK) {
                        java.sendBlockDig(1, pk.x, pk.y, pk.z, pk.face);
                    } else if (pk.action == PlayerActionPacket.ACTION_RESPAWN) {
                        java.sendEntityAction(7); // perform_respawn
                    } else if (pk.action == PlayerActionPacket.ACTION_START_SNEAK) {
                        java.sendEntityAction(1);
                    } else if (pk.action == PlayerActionPacket.ACTION_STOP_SNEAK) {
                        java.sendEntityAction(2);
                    } else if (pk.action == PlayerActionPacket.ACTION_START_SPRINT) {
                        java.sendEntityAction(4);
                    } else if (pk.action == PlayerActionPacket.ACTION_STOP_SPRINT) {
                        java.sendEntityAction(5);
                    }
                    break;
                }
                case BedrockProtocol.USE_ITEM_PACKET: {
                    UseItemPacket pk = BedrockPackets.decode(frame, UseItemPacket::new);
                    if (java == null) break;
                    // 0.14 的 UseItemPacket 有合法方块坐标且 face >= 0 表示放置方块
                    if (pk.face >= 0 && pk.y >= 0 && pk.y < 256) {
                        java.sendBlockPlace(pk.x, pk.y, pk.z, pk.face, 0);
                        java.sendArmAnimation(0);
                    } else {
                        java.sendArmAnimation(0);
                    }
                    break;
                }
                case BedrockProtocol.INTERACT_PACKET: {
                    InteractPacket pk = BedrockPackets.decode(frame, InteractPacket::new);
                    if (java == null) break;
                    Integer target = bedrockToJava.get(pk.target);
                    if (target != null && target >= 0) {
                        // 0.14: ACTION_LEFT_CLICK = 2 为攻击；也兼容 1
                        java.sendUseEntity(target, 1);
                    }
                    break;
                }
                case BedrockProtocol.BATCH_PACKET: {
                    for (byte[] sub : BedrockPackets.unbatch(frame)) {
                        handlePacket(sub);
                    }
                    break;
                }
                default:
                    break;
            }
        } catch (Exception e) {
            System.err.println("[Bridge] " + username + " 处理包 0x" + Integer.toHexString(pid)
                    + " 失败: " + e.getMessage());
        }
    }

    private void onLogin(byte[] frame) {
        String[] header = BedrockPackets.parseLoginHeader(frame);
        if (header == null) {
            disconnect("无效的登录包");
            return;
        }
        int protocol1 = Integer.parseInt(header[1]);
        if (protocol1 != BedrockProtocol.CURRENT_PROTOCOL) {
            disconnect("协议不匹配：需要 Bedrock 0.14.3 (协议 70)，当前 " + protocol1);
            return;
        }
        String name = header[0].replaceAll("[^A-Za-z0-9_\\-]", "_");
        if (name.isEmpty()) name = "BedrockPlayer";
        if (!server.getAuthHook().allow(name, addr, header)) {
            disconnect("登录被拒绝（未通过鉴权 / 白名单）");
            return;
        }
        username = name;
        uuid = UUID.fromString(header[4]);
        loggedIn = true;

        // JavaGameClient 是拉模式（需持续 tick 读取服务端下行包），
        // 每个 Bedrock 客户端启一个独立会话线程，避免阻塞 RakNet 收包线程。
        Thread session = new Thread(this::runJavaSession, "java-session-" + username);
        session.setDaemon(true);
        session.start();
    }

    private void runJavaSession() {
        try {
            java = new JavaGameClient(server.getJavaHost(), server.getJavaPort(), username, this);
            java.login();
            server.onClientLogin(this);
            while (loggedIn && java != null && !java.connection().isClosed()) {
                if (!java.tick()) break;
            }
            if (loggedIn) disconnect("与 Java 服务端连接已关闭");
        } catch (IOException e) {
            disconnect("无法连接 Java 1.14.4 服务端: " + e.getMessage());
        } catch (Throwable t) {
            System.err.println("[Bridge] " + username + " 会话异常: " + t);
            disconnect("会话异常: " + t.getMessage());
        }
    }

    public void disconnect(String reason) {
        System.out.println("[Bridge] " + (username == null ? addr : username) + " 断开: " + reason);
        DisconnectPacket pk = new DisconnectPacket();
        pk.message = reason;
        send(pk, p -> {});
        close();
    }

    public void close() {
        loggedIn = false;
        if (java != null) {
            java.connection().close();
            java = null;
        }
        server.onClientDisconnect(this);
    }

    // ------------------------------------------------------------------
    // Java 服务端 → Bedrock 客户端
    // ------------------------------------------------------------------

    @Override
    public void onJoinGame(int entityId, int dimension, double x, double y, double z,
                           String worldName, int difficulty) {
        this.javaSelfEid = entityId;
        javaToBedrock.put(entityId, bedrockSelfEid);
        bedrockToJava.put(bedrockSelfEid, entityId);

        PlayStatusPacket status = new PlayStatusPacket();
        status.status = PlayStatusPacket.LOGIN_SUCCESS;
        send(status, p -> {});

        StartGamePacket start = new StartGamePacket();
        start.seed = 0;
        start.dimension = 0;
        start.generator = 0;
        start.gamemode = 0;
        start.eid = bedrockSelfEid;
        start.spawnX = (int) x;
        start.spawnY = (int) y;
        start.spawnZ = (int) z;
        start.x = (float) x;
        start.y = (float) (y - 1.62);
        start.z = (float) z;
        start.unknownstr = "";
        start.b1 = true;
        start.b2 = true;
        start.b3 = false;
        send(start, p -> {});

        SetTimePacket time = new SetTimePacket();
        time.time = 6000;
        time.started = true;
        send(time, p -> {});

        send(new SetSpawnPositionPacket(), p -> {
            p.x = (int) x;
            p.y = (int) y;
            p.z = (int) z;
        });
        send(new ChunkRadiusUpdatePacket(), p -> p.radius = chunkRadius);

        PlayStatusPacket spawn = new PlayStatusPacket();
        spawn.status = PlayStatusPacket.PLAYER_SPAWN;
        send(spawn, p -> {});
        spawned = true;
        System.out.println("[Bridge] " + username + " 已加入 Java 世界 (selfEid=" + entityId + ")");
    }

    @Override
    public void onChunk(JavaGameClient.Chunk chunk) {
        long key = chunkKey(chunk.chunkX, chunk.chunkZ);
        if (sentChunks.containsKey(key)) return;
        sentChunks.put(key, Boolean.TRUE);
        if (sentChunks.size() > 4096) sentChunks.clear();
        try {
            byte[] data = server.getChunkConverter().convert(chunk);
            FullChunkDataPacket pk = new FullChunkDataPacket();
            pk.chunkX = chunk.chunkX;
            pk.chunkZ = chunk.chunkZ;
            pk.order = FullChunkDataPacket.ORDER_COLUMNS;
            pk.data = data;
            send(pk, p -> {});
        } catch (Exception e) {
            System.err.println("[Bridge] 区块转换失败 " + chunk.chunkX + "," + chunk.chunkZ + ": " + e);
        }
    }

    @Override
    public void onUnloadChunk(int x, int z) {
        sentChunks.remove(chunkKey(x, z));
    }

    @Override
    public void onEntity(JavaGameClient.Entity e) {
        long beid = eidFor(e.id);
        if (e.player) {
            AddPlayerPacket pk = new AddPlayerPacket();
            pk.uuid = e.uuid != null ? e.uuid : UUID.nameUUIDFromBytes(e.name.getBytes());
            pk.username = e.name.isEmpty() ? e.name : e.name;
            pk.eid = beid;
            pk.x = (float) e.x;
            pk.y = (float) (e.y - 1.62);
            pk.z = (float) e.z;
            pk.speedX = 0; pk.speedY = 0; pk.speedZ = 0;
            pk.pitch = e.pitch;
            pk.yaw = e.yaw;
            pk.item = new Item(0, 0, 0);
            pk.metadata = new EntityMetadata();
            send(pk, p -> {});
        } else {
            AddEntityPacket pk = new AddEntityPacket();
            pk.eid = beid;
            pk.type = 63; // 默认 humanoid 兜底，避免客户端渲染异常
            pk.x = (float) e.x;
            pk.y = (float) (e.y - 1.62);
            pk.z = (float) e.z;
            pk.yaw = e.yaw;
            pk.pitch = e.pitch;
            pk.metadata = new EntityMetadata();
            pk.links = new Object[0][];
            send(pk, p -> {});
        }
    }

    @Override
    public void onEntityRemove(int entityId) {
        removeEntity(entityId);
    }

    @Override
    public void onEntityDestroy(int[] ids) {
        for (int id : ids) removeEntity(id);
    }

    private void removeEntity(int javaEid) {
        Long beid = javaToBedrock.remove(javaEid);
        if (beid == null) return;
        bedrockToJava.remove(beid);
        if (beid == bedrockSelfEid) return;
        JavaGameClient.Entity e = java != null ? java.entities.get(javaEid) : null;
        if (e != null && e.player) {
            RemovePlayerPacket pk = new RemovePlayerPacket();
            pk.eid = beid;
            pk.uuid = e.uuid;
            send(pk, p -> {});
        } else {
            RemoveEntityPacket pk = new RemoveEntityPacket();
            pk.eid = beid;
            send(pk, p -> {});
        }
    }

    @Override
    public void onEntityMove(int entityId, double dx, double dy, double dz, boolean onGround) {
        moveEntity(entityId, dx, dy, dz, Float.NaN, Float.NaN);
    }

    @Override
    public void onEntityMoveLook(int entityId, double dx, double dy, double dz,
                                 float yaw, float pitch, boolean onGround) {
        moveEntity(entityId, dx, dy, dz, yaw, pitch);
    }

    @Override
    public void onEntityTeleport(int entityId, double x, double y, double z,
                                 float yaw, float pitch, boolean onGround) {
        Long beid = javaToBedrock.get(entityId);
        if (beid == null) return;
        JavaGameClient.Entity e = java != null ? java.entities.get(entityId) : null;
        if (e != null && e.player) {
            sendMovePlayer(beid, (float) x, (float) (y - 1.62), (float) z, yaw, pitch);
        } else {
            send(new MoveEntityPacket(), p -> p.entities = new MoveEntityPacket.Entry[]{
                    new MoveEntityPacket.Entry(beid, x, y - 1.62, z, yaw, yaw, pitch)
            });
        }
    }

    private void moveEntity(int entityId, double dx, double dy, double dz, float yaw, float pitch) {
        Long beid = javaToBedrock.get(entityId);
        if (beid == null) return;
        JavaGameClient.Entity e = java != null ? java.entities.get(entityId) : null;
        float nx = (float) ((e != null ? e.x : 0) + dx);
        float ny = (float) ((e != null ? e.y : 0) + dy - 1.62);
        float nz = (float) ((e != null ? e.z : 0) + dz);
        float nyaw = Float.isNaN(yaw) ? (e != null ? e.yaw : 0) : yaw;
        float npitch = Float.isNaN(pitch) ? (e != null ? e.pitch : 0) : pitch;
        if (e != null && e.player) {
            sendMovePlayer(beid, nx, ny, nz, nyaw, npitch);
        } else {
            send(new MoveEntityPacket(), p -> p.entities = new MoveEntityPacket.Entry[]{
                    new MoveEntityPacket.Entry(beid, nx, ny, nz, nyaw, nyaw, npitch)
            });
        }
    }

    private void sendMovePlayer(long beid, float x, float y, float z, float yaw, float pitch) {
        send(new MovePlayerPacket(), p -> {
            p.eid = beid;
            p.x = x; p.y = y; p.z = z;
            p.yaw = yaw;
            p.headYaw = yaw;
            p.pitch = pitch;
            p.mode = MovePlayerPacket.MODE_NORMAL;
            p.onGround = true;
        });
    }

    @Override
    public void onPlayerInfo(JavaGameClient.PlayerEntry entry, boolean remove) {
        if (remove) {
            // 实体销毁包会负责移除，这里不重复
        }
    }

    @Override
    public void onPosition(double x, double y, double z, float yaw, float pitch, int teleportId) {
        // 服务端纠正自身位置：同步回 Bedrock 客户端
        sendMovePlayer(bedrockSelfEid, (float) x, (float) (y - 1.62), (float) z, yaw, pitch);
    }

    @Override
    public void onTime(long worldAge, long timeOfDay) {
        send(new SetTimePacket(), p -> {
            p.time = (int) (timeOfDay % 24000);
            p.started = true;
        });
    }

    @Override
    public void onSpawnPosition(int x, int y, int z) {
        send(new SetSpawnPositionPacket(), p -> { p.x = x; p.y = y; p.z = z; });
    }

    @Override
    public void onChat(String json) {
        String text = extractChatText(json);
        if (text == null || text.isEmpty()) return;
        send(new TextPacket(), p -> {
            p.type = TextPacket.TYPE_CHAT;
            p.source = "";
            p.message = text;
            p.parameters = new String[0];
        });
    }

    @Override
    public void onHealth(float health, int food) {
        if (health <= 0) {
            send(new EntityEventPacket(), p -> {
                p.eid = bedrockSelfEid;
                p.event = EntityEventPacket.DEATH_ANIMATION;
            });
            return;
        }
        try {
            Attribute attr = Attribute.addAttribute(Attribute.MAX_HEALTH, "minecraft:health", 20, 0, 20, true);
            attr.setValue(health);
            send(new UpdateAttributesPacket(), p -> {
                p.entityId = bedrockSelfEid;
                p.entries = new Attribute[]{attr};
            });
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onAnimation(int entityId, int animation) {
        Long beid = javaToBedrock.get(entityId);
        if (beid == null) return;
        send(new EntityEventPacket(), p -> {
            p.eid = beid;
            p.event = EntityEventPacket.USE_ITEM;
        });
    }

    @Override
    public void onEntityVelocity(int entityId, double vx, double vy, double vz) {
        Long beid = javaToBedrock.get(entityId);
        if (beid == null) return;
        // Bedrock 速度单位是 Java 的 1/20（tick）
        send(new SetEntityMotionPacket(), p -> p.entities = new SetEntityMotionPacket.Entry[]{
                new SetEntityMotionPacket.Entry(beid, vx / 20.0, vy / 20.0, vz / 20.0)
        });
    }

    @Override
    public void onBlockChange(int x, int y, int z, int stateId) {
        if (y < 0 || y >= 128) return;
        int[] b = server.getStateToBedrock(stateId);
        send(new UpdateBlockPacket(), p -> p.records = new UpdateBlockPacket.Entry[]{
                new UpdateBlockPacket.Entry(x, z, y, b[0], b[1], UpdateBlockPacket.FLAG_ALL_PRIORITY)
        });
    }

    @Override
    public void onMultiBlockChange(List<int[]> entries) {
        List<byte[]> batch = new ArrayList<>();
        for (int[] e : entries) {
            if (e[1] < 0 || e[1] >= 128) continue;
            int[] b = server.getStateToBedrock(e[3]);
            UpdateBlockPacket pk = new UpdateBlockPacket();
            pk.records = new UpdateBlockPacket.Entry[]{
                    new UpdateBlockPacket.Entry(e[0], e[2], e[1], b[0], b[1], UpdateBlockPacket.FLAG_ALL_PRIORITY)
            };
            batch.add(BedrockPackets.frame(pk));
        }
        sendBatch(batch);
    }

    @Override
    public void onDisconnect(String reason) {
        disconnect("与 Java 服务端断开: " + reason);
    }

    @Override
    public void onUnknown(int packetId, PacketBuffer buf) {
        if (packetId == 0x21) {
            System.err.println("[Bridge] LevelChunk 解析失败: " + buf.hex(64));
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private long eidFor(int javaEid) {
        Long beid = javaToBedrock.get(javaEid);
        if (beid != null) return beid;
        beid = EID_ALLOC.incrementAndGet();
        javaToBedrock.put(javaEid, beid);
        bedrockToJava.put(beid, javaEid);
        return beid;
    }

    private static long chunkKey(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }

    private <T extends DataPacket> void send(T pk, java.util.function.Consumer<T> fill) {
        if (!loggedIn) return;
        fill.accept(pk);
        server.sendToClient(addr, BedrockPackets.frame(pk));
    }

    private void sendBatch(List<byte[]> frames) {
        if (!loggedIn || frames.isEmpty()) return;
        server.sendToClient(addr, BedrockPackets.batch(frames));
    }

    /** 从 1.14.4 聊天 JSON 文本组件中提取纯文本 */
    private static String extractChatText(String json) {
        if (json == null || json.isEmpty()) return "";
        String s = json.trim();
        if (!s.startsWith("{")) return s;
        // 简单解析 {"text":"..."} 或 {"translate":"...","with":["..."]}
        StringBuilder sb = new StringBuilder();
        int idx = s.indexOf("\"text\"");
        if (idx >= 0) {
            int colon = s.indexOf(':', idx + 6);
            String val = parseJsonString(s, colon + 1);
            if (val != null) sb.append(val);
        }
        int tr = s.indexOf("\"translate\"");
        int with = s.indexOf("\"with\"");
        if (tr >= 0 && with > tr) {
            int arr = s.indexOf('[', with);
            if (arr >= 0) {
                int p = arr + 1;
                while (p < s.length()) {
                    while (p < s.length() && s.charAt(p) != '"' && s.charAt(p) != ']') p++;
                    if (p >= s.length() || s.charAt(p) == ']') break;
                    String val = parseJsonString(s, p);
                    if (val == null) break;
                    sb.append(val).append(' ');
                    p += val.length() + 2;
                }
            }
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? "" : out;
    }

    private static String parseJsonString(String s, int quotePos) {
        if (quotePos >= s.length() || s.charAt(quotePos) != '"') return null;
        StringBuilder sb = new StringBuilder();
        for (int i = quotePos + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 'n') sb.append('\n');
                else if (n == 't') sb.append('\t');
                else sb.append(n);
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }
}
