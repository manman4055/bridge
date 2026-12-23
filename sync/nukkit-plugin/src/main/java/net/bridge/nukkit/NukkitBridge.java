package net.bridge.nukkit;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.entity.Entity;
import cn.nukkit.entity.data.EntityMetadata;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.Listener;
import cn.nukkit.event.block.BlockBreakEvent;
import cn.nukkit.event.block.BlockPlaceEvent;
import cn.nukkit.event.entity.EntityDamageByEntityEvent;
import cn.nukkit.event.entity.EntityDamageEvent;
import cn.nukkit.event.entity.EntityDeathEvent;
import cn.nukkit.event.player.PlayerChatEvent;
import cn.nukkit.event.player.PlayerCreationEvent;
import cn.nukkit.event.player.PlayerLoginEvent;
import cn.nukkit.event.player.PlayerJoinEvent;
import cn.nukkit.event.player.PlayerQuitEvent;
import cn.nukkit.item.Item;
import cn.nukkit.level.Level;
import cn.nukkit.level.format.generic.BaseFullChunk;
import cn.nukkit.math.Vector3;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.DoubleTag;
import cn.nukkit.nbt.tag.FloatTag;
import cn.nukkit.nbt.tag.ListTag;
import cn.nukkit.network.protocol.AddEntityPacket;
import cn.nukkit.network.protocol.AddPlayerPacket;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.FullChunkDataPacket;
import cn.nukkit.network.protocol.MoveEntityPacket;
import cn.nukkit.network.protocol.MovePlayerPacket;
import cn.nukkit.network.protocol.RemoveEntityPacket;
import cn.nukkit.network.protocol.RemovePlayerPacket;
import cn.nukkit.network.protocol.UpdateBlockPacket;
import cn.nukkit.plugin.PluginBase;
import com.google.gson.JsonObject;
import net.bridge.sync.BedrockChunkCodec;
import net.bridge.sync.IdMapper;
import net.bridge.sync.SyncLink;
import net.bridge.sync.SyncMessage;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Nukkit 0.14.3 侧服务端互通插件。
 * 直连 Paper 1.14.4 侧 BridgeSync 插件，双向同步玩家实体、生物实体、方块与聊天。
 */
public final class NukkitBridge extends PluginBase implements Listener {

    private static final AtomicLong EID = new AtomicLong(200000);
    private static final double EYE_OFFSET = 1.62; // Bedrock 脚底 Y ↔ Java 视点 Y

    private IdMapper mapper;
    private SyncLink link;
    private String mode = "client";
    private String host = "127.0.0.1";
    private int port = 25566;
    private String worldAuthority = "java";
    private int syncRadius = 3;
    private boolean suppressBlockEvents = false;

    /** 对端玩家 id -> 虚拟实体信息 */
    private final Map<String, Virtual> remotePlayers = new LinkedHashMap<>();
    /** 对端生物 key -> 虚拟实体信息（贴图镜像，用于无法实体化的类型） */
    private final Map<String, Virtual> remoteEntities = new LinkedHashMap<>();
    /** 对端生物 key -> 本地真实实体（有 AI、可击杀、有掉落） */
    private final Map<String, Entity> realEntities = new HashMap<>();
    /** 本地真实实体 eid -> 对端 key */
    private final Map<Long, String> realKeys = new HashMap<>();
    /** 本地玩家上次广播位置 */
    private final Map<String, double[]> lastPlayerMove = new HashMap<>();
    /** 本地生物上次广播位置 */
    private final Map<Long, double[]> lastEntityMove = new HashMap<>();

    /**
     * 可实体化为 Nukkit 真实实体的 Java 生物类型（Bukkit 小写类型名 → Nukkit 注册名）。
     * Nukkit 0.14.3 只有这些实体类；其余类型走贴图镜像。
     * 注意：0.14.3 协议没有羊肉（0.15 才加入），羊死亡原生掉落羊毛；
     * 牛掉生牛肉、猪掉猪排、鸡掉鸡肉（均原生支持）。
     */
    private static final Map<String, String> REAL_TYPES = new HashMap<>();
    static {
        REAL_TYPES.put("sheep", "Sheep");
        REAL_TYPES.put("cow", "Cow");
        REAL_TYPES.put("pig", "Pig");
        REAL_TYPES.put("chicken", "Chicken");
        REAL_TYPES.put("rabbit", "Rabbit");
        REAL_TYPES.put("wolf", "Wolf");
        REAL_TYPES.put("ocelot", "Ocelot");
        REAL_TYPES.put("creeper", "Creeper");
    }

    private static final class Virtual {
        final long eid;
        final int type;
        final String name;
        final UUID uuid;
        double x, y, z;
        float yaw, pitch;

        Virtual(long eid, int type, String name, UUID uuid, double x, double y, double z, float yaw, float pitch) {
            this.eid = eid; this.type = type; this.name = name; this.uuid = uuid;
            this.x = x; this.y = y; this.z = z; this.yaw = yaw; this.pitch = pitch;
        }
    }

    @Override
    public void onEnable() {
        loadConfig();
        try {
            mapper = new IdMapper();
        } catch (Exception e) {
            getLogger().error("加载映射表失败: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(this, this);
        link = new SyncLink(mode, host, port, "nukkit", this::onSyncMessage);
        link.start();
        getServer().getScheduler().scheduleDelayedTask(this::tick, 10);
        getLogger().info("BridgeSync 已启用: mode=" + mode + " target=" + host + ":" + port
                + " authority=" + worldAuthority + " states=" + mapper.stateCount());
    }

    @Override
    public void onDisable() {
        if (link != null) link.stop();
    }

    private void loadConfig() {
        try {
            File dir = getDataFolder();
            if (!dir.exists()) dir.mkdirs();
            File cfg = new File(dir, "config.yml");
            if (!cfg.exists()) {
                String def = "# Nukkit 0.14.3 <-> Paper 1.14.4 服务端直连同步\n"
                        + "mode: client            # client=主动连对端, server=等待对端连入\n"
                        + "host: 127.0.0.1         # 对端服务端地址（mode=client 时生效）\n"
                        + "port: 25566             # 同步链路端口\n"
                        + "world-authority: java   # 世界权威：java 或 nukkit\n"
                        + "sync-radius: 3          # 初次地形同步半径（区块）\n";
                Files.write(cfg.toPath(), def.getBytes(StandardCharsets.UTF_8));
            }
            for (String line : Files.readAllLines(cfg.toPath(), StandardCharsets.UTF_8)) {
                line = line.trim();
                int hash = line.indexOf('#');
                if (hash >= 0) line = line.substring(0, hash).trim();
                if (line.isEmpty()) continue;
                int i = line.indexOf(':');
                if (i < 0) continue;
                String k = line.substring(0, i).trim();
                String v = line.substring(i + 1).trim();
                if (k.equals("mode")) mode = v;
                else if (k.equals("host")) host = v;
                else if (k.equals("port")) port = Integer.parseInt(v);
                else if (k.equals("world-authority")) worldAuthority = v;
                else if (k.equals("sync-radius")) syncRadius = Integer.parseInt(v);
            }
        } catch (Exception e) {
            getLogger().warning("读取配置失败，使用默认值: " + e.getMessage());
        }
    }

    // ====================== 本端事件 → 对端 ======================

    @EventHandler
    public void onPlayerCreate(PlayerCreationEvent e) {
        getLogger().info("[DBG] PlayerCreationEvent: " + e.getAddress() + ":" + e.getPort());
    }

    @EventHandler
    public void onPlayerLogin(PlayerLoginEvent e) {
        getLogger().info("[DBG] PlayerLoginEvent: " + e.getPlayer().getName() + " from " + e.getPlayer().getAddress());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        send(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                p.getX(), p.getY() + EYE_OFFSET, p.getZ(), (float) p.getYaw(), (float) p.getPitch(), (float) p.getHealth()));
        // 把已缓存的对端虚拟玩家/实体补给新加入的玩家
        for (Virtual v : remotePlayers.values()) {
            p.dataPacket(buildAddPlayer(v));
        }
        for (Virtual v : remoteEntities.values()) {
            p.dataPacket(buildAddEntity(v));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        lastPlayerMove.remove(p.getUniqueId().toString());
        send(SyncMessage.playerQuit(p.getUniqueId().toString()));
    }

    @EventHandler
    public void onChat(PlayerChatEvent e) {
        send(SyncMessage.chat(e.getPlayer().getName(), e.getMessage()));
    }

    @EventHandler
    public void onBlockBreak(BlockBreakEvent e) {
        broadcastBlock(e.getBlock(), "break");
    }

    @EventHandler
    public void onBlockPlace(BlockPlaceEvent e) {
        broadcastBlock(e.getBlock(), "place");
    }

    private void broadcastBlock(Block b, String action) {
        if (suppressBlockEvents || b == null) return;
        int x = (int) b.getX(), y = (int) b.getY(), z = (int) b.getZ();
        int state = mapper.bedrockToState(b.getId(), b.getDamage());
        // 统一向对端广播权威方块变化；若本端非权威，对端会回传权威结果
        send(SyncMessage.blockChange(x, y, z, state, "nukkit:" + action));
    }

    // 注意：Nukkit 0.14.3 的事件派发会把父类 EntityDamageEvent 也传给子类参数的
    // 处理方法（argument type mismatch），因此两个伤害事件必须合并为一个方法处理。
    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        Entity victim = e.getEntity();
        boolean byEntity = e instanceof EntityDamageByEntityEvent;
        // 玩家的环境伤害（摔落/溺水等）不同步，与原有行为一致
        if (victim instanceof Player && !byEntity) return;
        String key = realKeys.get(victim.getId());
        String target;
        if (key != null) {
            // 本地镜像的真实生物 → 通知 Java 侧同步伤害（key 即 Java 侧实体标识）
            target = key;
        } else if (victim instanceof Player) {
            target = ((Player) victim).getUniqueId().toString();
        } else {
            target = "nukkit:" + victim.getId();
        }
        String by = "";
        if (byEntity) {
            Entity damager = ((EntityDamageByEntityEvent) e).getDamager();
            by = damager instanceof Player
                    ? ((Player) damager).getUniqueId().toString() : "nukkit:" + damager.getId();
        }
        send(SyncMessage.damage(target, by, e.getDamage()));
    }

    /**
     * 生物死亡：清理映射。掉落由 EntityLiving 原生路径完成
     * （EntitySheep→羊毛、EntityCow→生牛肉、EntityPig→猪排、EntityChicken→鸡肉/羽毛）。
     */
    @EventHandler
    public void onEntityDeath(EntityDeathEvent e) {
        Entity ent = e.getEntity();
        String key = realKeys.remove(ent.getId());
        if (key != null) {
            realEntities.remove(key);
            lastEntityMove.remove(ent.getId());
        }
    }

    /** 每 0.25 秒扫描本地玩家与生物位置，节流广播 */
    private void tick() {
        if (link != null && link.isConnected()) {
            for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                String id = p.getUniqueId().toString();
                double x = p.getX(), y = p.getY() + EYE_OFFSET, z = p.getZ();
                double[] last = lastPlayerMove.get(id);
                if (last == null || dist2(last, x, y, z, (float) p.getYaw(), (float) p.getPitch()) > 0.0025) {
                    lastPlayerMove.put(id, new double[]{x, y, z, (float) p.getYaw(), (float) p.getPitch()});
                    send(SyncMessage.playerMove(id, x, y, z, (float) p.getYaw(), (float) p.getPitch()));
                }
            }
            Level level = Server.getInstance().getDefaultLevel();
            for (Entity ent : level.getEntities()) {
                if (ent instanceof Player || realKeys.containsKey(ent.getId())) continue;
                long eid = ent.getId();
                // 实体坐标不加视高（视高约定只用于玩家），Java 侧按脚底处理
                double x = ent.getX(), y = ent.getY(), z = ent.getZ();
                double[] last = lastEntityMove.get(eid);
                if (last == null || dist2(last, x, y, z, (float) ent.getYaw(), (float) ent.getPitch()) > 0.01) {
                    lastEntityMove.put(eid, new double[]{x, y, z, (float) ent.getYaw(), (float) ent.getPitch()});
                    send(SyncMessage.entitySpawn("nukkit:" + eid,
                            IdMapper.bedrockEntityToJava(ent.getNetworkId()),
                            x, y, z, (float) ent.getYaw(), (float) ent.getPitch(), (float) ent.getHealth(), ent.getNameTag()));
                }
            }
        }
        getServer().getScheduler().scheduleDelayedTask(this::tick, 5);
    }

    private static double dist2(double[] a, double x, double y, double z, float yaw, float pitch) {
        double dx = a[0] - x, dy = a[1] - y, dz = a[2] - z;
        return dx * dx + dy * dy + dz * dz + Math.pow(a[3] - yaw, 2) * 0.01 + Math.pow(a[4] - pitch, 2) * 0.01;
    }

    // ====================== 对端消息 → 本端 ======================

    private void onSyncMessage(JsonObject m) {
        String t = SyncMessage.t(m);
        switch (t) {
            case "HELLO": {
                String side = SyncMessage.s(m, "side");
                getLogger().info("对端服务端已握手: " + side);
                // 链路建立后：上报在线玩家 + 请求地形同步
                for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                    send(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                            p.getX(), p.getY() + EYE_OFFSET, p.getZ(), (float) p.getYaw(), (float) p.getPitch(), (float) p.getHealth()));
                }
                if ("java".equals(worldAuthority)) {
                    send(SyncMessage.syncRequest(syncRadius));
                } else {
                    sendChunksAroundSpawn(syncRadius);
                }
                break;
            }
            case "PLAYER_JOIN": {
                String id = SyncMessage.s(m, "id");
                String name = SyncMessage.s(m, "name");
                Virtual v = new Virtual(EID.incrementAndGet(), 63, name, uuidOf(id),
                        SyncMessage.d(m, "x"), SyncMessage.d(m, "y") - EYE_OFFSET, SyncMessage.d(m, "z"),
                        SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch"));
                remotePlayers.put(id, v);
                broadcast(buildAddPlayer(v));
                getLogger().info("Java 玩家进入: " + name);
                Server.getInstance().broadcastMessage("§b[Java] " + name + " 加入了游戏");
                break;
            }
            case "PLAYER_QUIT": {
                String id = SyncMessage.s(m, "id");
                Virtual v = remotePlayers.remove(id);
                if (v != null) {
                    RemovePlayerPacket pk = new RemovePlayerPacket();
                    pk.eid = v.eid;
                    pk.uuid = v.uuid;
                    broadcast(pk);
                    Server.getInstance().broadcastMessage("§b[Java] " + v.name + " 退出了游戏");
                }
                break;
            }
            case "PLAYER_MOVE": {
                Virtual v = remotePlayers.get(SyncMessage.s(m, "id"));
                if (v != null) {
                    v.x = SyncMessage.d(m, "x");
                    v.y = SyncMessage.d(m, "y") - EYE_OFFSET;
                    v.z = SyncMessage.d(m, "z");
                    v.yaw = SyncMessage.f(m, "yaw");
                    v.pitch = SyncMessage.f(m, "pitch");
                    MovePlayerPacket pk = new MovePlayerPacket();
                    pk.eid = v.eid;
                    pk.x = (float) v.x; pk.y = (float) v.y; pk.z = (float) v.z;
                    pk.yaw = v.yaw; pk.headYaw = v.yaw; pk.pitch = v.pitch;
                    pk.mode = MovePlayerPacket.MODE_NORMAL;
                    broadcast(pk);
                }
                break;
            }
            case "ENTITY_SPAWN": {
                String key = SyncMessage.s(m, "key");
                // Java 侧实体坐标就是脚底位置，不需要减视高（视高约定只用于玩家）
                double x = SyncMessage.d(m, "x"), y = SyncMessage.d(m, "y"), z = SyncMessage.d(m, "z");
                float yaw = SyncMessage.f(m, "yaw"), pitch = SyncMessage.f(m, "pitch");
                Entity real = realEntities.get(key);
                if (real != null) {
                    if (real.closed) {
                        // 实体已随区块卸载被关闭，清理映射，等待下一条消息重建
                        realEntities.remove(key);
                        realKeys.remove(real.getId());
                        break;
                    }
                    // 已有真实实体：平时交给本地 AI 行走，只在远距离漂移时纠偏
                    double dx = real.getX() - x, dy = real.getY() - y, dz = real.getZ() - z;
                    if (dx * dx + dy * dy + dz * dz > 16) {
                        real.teleport(new Vector3(x, y, z));
                    }
                    break;
                }
                // 尝试实体化：生成 Nukkit 真实实体（有 AI、可击杀、有掉落）
                if (spawnReal(key, SyncMessage.s(m, "type"), x, y, z, yaw)) {
                    break;
                }
                // 无法实体化的类型 → 贴图镜像
                Virtual v = remoteEntities.get(key);
                if (v == null) {
                    int type = IdMapper.javaEntityToBedrock(SyncMessage.s(m, "type"));
                    v = new Virtual(EID.incrementAndGet(), type, SyncMessage.s(m, "name"), null,
                            x, y, z, yaw, pitch);
                    remoteEntities.put(key, v);
                    broadcast(buildAddEntity(v));
                } else {
                    v.x = x; v.y = y; v.z = z; v.yaw = yaw; v.pitch = pitch;
                    broadcast(buildMoveEntity(v));
                }
                break;
            }
            case "ENTITY_MOVE": {
                String key = SyncMessage.s(m, "key");
                Entity real = realEntities.get(key);
                if (real != null) {
                    if (real.closed) {
                        realEntities.remove(key);
                        realKeys.remove(real.getId());
                        break;
                    }
                    double x = SyncMessage.d(m, "x"), y = SyncMessage.d(m, "y"), z = SyncMessage.d(m, "z");
                    double dx = real.getX() - x, dy = real.getY() - y, dz = real.getZ() - z;
                    if (dx * dx + dy * dy + dz * dz > 16) {
                        real.teleport(new Vector3(x, y, z));
                    }
                    break;
                }
                Virtual v = remoteEntities.get(key);
                if (v != null) {
                    v.x = SyncMessage.d(m, "x");
                    v.y = SyncMessage.d(m, "y") - EYE_OFFSET;
                    v.z = SyncMessage.d(m, "z");
                    v.yaw = SyncMessage.f(m, "yaw");
                    v.pitch = SyncMessage.f(m, "pitch");
                    broadcast(buildMoveEntity(v));
                }
                break;
            }
            case "ENTITY_DESPAWN": {
                String key = SyncMessage.s(m, "key");
                Entity real = realEntities.remove(key);
                if (real != null) {
                    realKeys.remove(real.getId());
                    lastEntityMove.remove(real.getId());
                    if (!real.closed) real.close();
                    break;
                }
                Virtual v = remoteEntities.remove(key);
                if (v != null) {
                    RemoveEntityPacket pk = new RemoveEntityPacket();
                    pk.eid = v.eid;
                    broadcast(pk);
                }
                break;
            }
            case "CHAT": {
                String name = SyncMessage.s(m, "name");
                String msg = SyncMessage.s(m, "msg");
                Server.getInstance().broadcastMessage("§b[Java] §f" + name + "§7: " + msg);
                break;
            }
            case "BLOCK_CHANGE": {
                int x = SyncMessage.i(m, "x"), y = SyncMessage.i(m, "y"), z = SyncMessage.i(m, "z");
                int state = SyncMessage.i(m, "state");
                int packed = mapper.stateToBedrock(state);
                int id = packed >>> 4, meta = packed & 0x0F;
                Level level = Server.getInstance().getDefaultLevel();
                suppressBlockEvents = true;
                try {
                    level.setBlock(new Vector3(x, y, z), Block.get(id, meta), false);
                } finally {
                    suppressBlockEvents = false;
                }
                UpdateBlockPacket pk = new UpdateBlockPacket();
                pk.records = new UpdateBlockPacket.Entry[]{
                        new UpdateBlockPacket.Entry(x, z, y, id, meta, UpdateBlockPacket.FLAG_ALL_PRIORITY)
                };
                broadcast(pk);
                break;
            }
            case "DAMAGE": {
                String target = SyncMessage.s(m, "target");
                float amount = SyncMessage.f(m, "amount");
                if (target.startsWith("nukkit:")) {
                    long eid = Long.parseLong(target.substring(7));
                    Entity ent = Server.getInstance().getDefaultLevel().getEntity(eid);
                    if (ent != null && !(ent instanceof Player)) {
                        ent.setHealth(Math.max(0, ent.getHealth() - amount));
                    }
                } else if (target.startsWith("java:")) {
                    // Java 侧生物被 Java 玩家/环境伤害 → 同步到本地真实镜像实体
                    // （掉落在 Java 侧原生生成，本端死亡不重复掉落）
                    Entity real = realEntities.get(target);
                    if (real != null && !real.closed) {
                        real.setHealth(Math.max(0, real.getHealth() - amount));
                    }
                } else {
                    Player p = findPlayer(UUID.fromString(target));
                    if (p != null) {
                        p.setHealth(Math.max(0, p.getHealth() - amount));
                    }
                }
                break;
            }
            case "CHUNK": {
                applyChunk(SyncMessage.i(m, "cx"), SyncMessage.i(m, "cz"), SyncMessage.s(m, "data"));
                break;
            }
            case "SYNC_REQUEST": {
                if ("nukkit".equals(worldAuthority)) {
                    sendChunksAroundSpawn(Math.min(6, SyncMessage.i(m, "radius")));
                }
                break;
            }
            default:
                break;
        }
    }

    private void applyChunk(int cx, int cz, String dataB64) {
        try {
            byte[] columns = BedrockChunkCodec.decompressB64(dataB64);
            int[] blocks = BedrockChunkCodec.decode(columns);
            Level level = Server.getInstance().getDefaultLevel();
            BaseFullChunk chunk = level.getChunk(cx, cz, true);
            if (chunk == null) return;
            suppressBlockEvents = true;
            try {
                for (int i = 0; i < blocks.length; i++) {
                    int y = i >>> 8, rem = i & 0xFF;
                    int x = rem >>> 4, z = rem & 0x0F;
                    chunk.setBlock(x, y, z, blocks[i] >>> 4, blocks[i] & 0x0F);
                }
            } finally {
                suppressBlockEvents = false;
            }
            // 刷新已加载该区块的客户端
            FullChunkDataPacket pk = new FullChunkDataPacket();
            pk.chunkX = cx; pk.chunkZ = cz; pk.order = 0; pk.data = columns;
            broadcast(pk);
        } catch (Exception e) {
            getLogger().warning("应用区块失败 (" + cx + "," + cz + "): " + e.getMessage());
        }
    }

    private void sendChunksAroundSpawn(int radius) {
        Level level = Server.getInstance().getDefaultLevel();
        Vector3 spawn = level.getSpawnLocation();
        int pcx = ((int) spawn.getX()) >> 4, pcz = ((int) spawn.getZ()) >> 4;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int cx = pcx + dx, cz = pcz + dz;
                BaseFullChunk chunk = level.getChunk(cx, cz, true);
                if (chunk == null) continue;
                int[] blocks = new int[BedrockChunkCodec.HEIGHT * 256];
                for (int y = 0; y < BedrockChunkCodec.HEIGHT; y++) {
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            blocks[y * 256 + z * 16 + x] = (chunk.getBlockId(x, y, z) << 4)
                                    | (chunk.getBlockData(x, y, z) & 0x0F);
                        }
                    }
                }
                try {
                    send(SyncMessage.chunk(cx, cz, BedrockChunkCodec.compressB64(BedrockChunkCodec.encode(blocks))));
                } catch (Exception ignored) {}
            }
        }
    }

    /**
     * 把 Java 侧生物实体化为 Nukkit 真实实体（有 AI、可击杀、有原生掉落）。
     * 类型不在 REAL_TYPES 内则返回 false，走贴图镜像。
     */
    private boolean spawnReal(String key, String javaType, double x, double y, double z, float yaw) {
        if (javaType == null) return false;
        String nukkitName = REAL_TYPES.get(javaType.toLowerCase());
        if (nukkitName == null) return false;
        try {
            Level level = Server.getInstance().getDefaultLevel();
            BaseFullChunk chunk = level.getChunk(((int) x) >> 4, ((int) z) >> 4, true);
            if (chunk == null) return false;
            CompoundTag nbt = new CompoundTag()
                    .putList(new ListTag<DoubleTag>("Pos")
                            .add(new DoubleTag("", x)).add(new DoubleTag("", y)).add(new DoubleTag("", z)))
                    .putList(new ListTag<DoubleTag>("Motion")
                            .add(new DoubleTag("", 0)).add(new DoubleTag("", 0)).add(new DoubleTag("", 0)))
                    .putList(new ListTag<FloatTag>("Rotation")
                            .add(new FloatTag("", yaw)).add(new FloatTag("", 0)));
            Entity ent = Entity.createEntity(nukkitName, chunk, nbt);
            if (ent == null) return false;
            ent.spawnToAll();
            realEntities.put(key, ent);
            realKeys.put(ent.getId(), key);
            getLogger().info("Java 生物已实体化: " + nukkitName + " [" + key + "] @ "
                    + ((int) x) + "," + ((int) y) + "," + ((int) z));
            return true;
        } catch (Exception e) {
            getLogger().warning("实体化失败 " + javaType + " -> " + nukkitName + ": " + e.getMessage());
            return false;
        }
    }

    private static AddPlayerPacket buildAddPlayer(Virtual v) {
        AddPlayerPacket pk = new AddPlayerPacket();
        pk.uuid = v.uuid;
        pk.username = v.name;
        pk.eid = v.eid;
        pk.x = (float) v.x; pk.y = (float) v.y; pk.z = (float) v.z;
        pk.yaw = v.yaw; pk.pitch = v.pitch;
        pk.item = Item.get(0, 0, 0);
        pk.metadata = new EntityMetadata().putString(2, v.name); // 0.14 DATA_NAMETAG = 2
        return pk;
    }

    private static AddEntityPacket buildAddEntity(Virtual v) {
        AddEntityPacket pk = new AddEntityPacket();
        pk.eid = v.eid;
        pk.type = v.type;
        pk.x = (float) v.x; pk.y = (float) v.y; pk.z = (float) v.z;
        pk.yaw = v.yaw; pk.pitch = v.pitch;
        pk.metadata = new EntityMetadata();
        if (v.name != null && !v.name.isEmpty()) pk.metadata.putString(2, v.name);
        return pk;
    }

    private static MoveEntityPacket buildMoveEntity(Virtual v) {
        MoveEntityPacket pk = new MoveEntityPacket();
        pk.entities = new MoveEntityPacket.Entry[]{
                new MoveEntityPacket.Entry(v.eid, v.x, v.y, v.z, v.yaw, v.yaw, v.pitch)
        };
        return pk;
    }

    private void broadcast(DataPacket pk) {
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            p.dataPacket(pk);
        }
    }

    private void send(JsonObject msg) {
        if (link != null) link.send(msg);
    }

    private static Player findPlayer(UUID uuid) {
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            if (p.getUniqueId().equals(uuid)) return p;
        }
        return null;
    }

    private static UUID uuidOf(String s) {
        try { return UUID.fromString(s); } catch (Exception e) { return UUID.nameUUIDFromBytes(s.getBytes(StandardCharsets.UTF_8)); }
    }
}
