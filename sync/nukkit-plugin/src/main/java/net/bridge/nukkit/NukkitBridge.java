package net.bridge.nukkit;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.blockentity.BlockEntitySpawnable;
import cn.nukkit.entity.Entity;
import cn.nukkit.entity.EntityHuman;
import cn.nukkit.entity.data.Skin;
import cn.nukkit.entity.item.EntityItem;
import cn.nukkit.entity.projectile.EntityArrow;
import cn.nukkit.entity.passive.EntityPig;
import cn.nukkit.entity.passive.EntitySheep;
import cn.nukkit.entity.passive.EntityCow;
import cn.nukkit.entity.passive.EntityChicken;
import cn.nukkit.entity.data.EntityMetadata;
import cn.nukkit.entity.data.Skin;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.Listener;
import cn.nukkit.event.block.BlockBreakEvent;
import cn.nukkit.event.block.BlockPlaceEvent;
import cn.nukkit.event.entity.EntityDamageByEntityEvent;
import cn.nukkit.event.entity.EntityDamageEvent;
import cn.nukkit.event.entity.EntityDeathEvent;
import cn.nukkit.event.player.PlayerDeathEvent;
import cn.nukkit.event.player.PlayerChatEvent;
import cn.nukkit.event.player.PlayerCreationEvent;
import cn.nukkit.event.player.PlayerLoginEvent;
import cn.nukkit.event.player.PlayerJoinEvent;
import cn.nukkit.event.player.PlayerQuitEvent;
import cn.nukkit.event.player.PlayerRespawnEvent;
import cn.nukkit.event.server.DataPacketSendEvent;
import cn.nukkit.event.server.DataPacketReceiveEvent;
import cn.nukkit.event.server.QueryRegenerateEvent;
import cn.nukkit.event.player.PlayerCommandPreprocessEvent;
import cn.nukkit.item.Item;
import cn.nukkit.level.Level;
import cn.nukkit.level.Location;
import cn.nukkit.level.generator.Generator;
import cn.nukkit.level.format.generic.BaseFullChunk;
import cn.nukkit.math.Vector3;
import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.DoubleTag;
import cn.nukkit.nbt.tag.FloatTag;
import cn.nukkit.nbt.tag.ListTag;
import cn.nukkit.network.protocol.AddEntityPacket;
import cn.nukkit.network.protocol.AddPlayerPacket;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.EntityEventPacket;
import cn.nukkit.network.protocol.FullChunkDataPacket;
import cn.nukkit.network.protocol.InteractPacket;
import cn.nukkit.network.protocol.MoveEntityPacket;
import cn.nukkit.network.protocol.MovePlayerPacket;
import cn.nukkit.network.protocol.PlayerListPacket;
import cn.nukkit.network.protocol.RemoveEntityPacket;
import cn.nukkit.network.protocol.RemovePlayerPacket;
import cn.nukkit.network.protocol.UpdateBlockPacket;
import cn.nukkit.plugin.PluginBase;
import cn.nukkit.utils.Binary;
import cn.nukkit.utils.BinaryStream;
import com.google.gson.JsonObject;
import net.bridge.sync.BedrockChunkCodec;
import net.bridge.sync.IdMapper;
import net.bridge.sync.SyncLink;
import net.bridge.sync.SyncMessage;

import java.io.File;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Nukkit 0.14.3 侧服务端互通插件。
 * 直连 Paper 1.14.4 侧 BridgeSync 插件，双向同步玩家实体、生物实体、方块与聊天。
 */
public final class NukkitBridge extends PluginBase implements Listener {

    @Override
    public void onLoad() {
        // 注册自定义末影人（0.14.3 无自带实现），供 Java 端末影人实体化
        cn.nukkit.entity.Entity.registerEntity("Enderman", BridgeEnderman.class);
    }

    private static final AtomicLong EID = new AtomicLong(200000);
    // 坐标口径（2026-12-27 统一）：链路两端玩家/实体一律传脚底 Y。
    // Bukkit Location、Nukkit Entity、NMS Entity.locY、基岩协议均为脚底，
    // 此前对玩家做 ±1.62 视点换算导致 Java 玩家镜像在基岩端沉入地下，
    // 基岩玩家镜像在 Java 端悬空，已全部移除

    private IdMapper mapper;
    private SyncLink link;
    private String mode = "client";
    private String host = "127.0.0.1";
    private int port = 25566;
    private String worldAuthority = "java";
    private int syncRadius = 3;
    private boolean suppressBlockEvents = false;
    private long chunkBroadcastCount = 0;
    /** 已从 Java 端同步过地形并广播给客户端的区块（dim:cx,cz）。
     *  单一地形来源：客户端只允许收到 Java 端地形，Nukkit 原生地形一律拦截。 */
    private final Set<String> syncedChunks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 已向 Java 端发起过补推请求的区块 → 上次请求时刻（tick）。
     *  超时未同步则允许重新请求：请求或响应在隧道中丢失时，若永久去重，
     *  该区块在客户端将永远不可见（能交互但无贴图、进不去）。 */
    private final Map<String, Long> requestedChunks = new java.util.concurrent.ConcurrentHashMap<>();
    /** 区块补推失败计数：连续 2 次未同步后改发 force=true，绕过 Java 端 pushedChunks 去重
     *  （Java 端标记已推但下界世界未就绪丢弃过区块时，普通请求会被永久去重跳过 → 地形永远不到 → 盘旋） */
    private final Map<String, Integer> chunkFailCounts = new java.util.concurrent.ConcurrentHashMap<>();
    /** 客户端请求但尚未同步的区块队列：限速向 Java 补齐，让地形线性加载 */
    private final java.util.ArrayDeque<int[]> pendingChunkReqs = new java.util.ArrayDeque<>();
    private final Set<String> pendingChunkReqKeys = new HashSet<>();
    /** 上次把在线玩家数据落盘的时刻（tick） */
    private long lastPlayerSaveTick = 0;
    /** 区块地形尚未同步时挂起的实体生成消息（key → 原始消息），地形同步后补生成 */
    private final Map<String, JsonObject> pendingSpawns = new HashMap<>();
    /** 已到生成时机的挂起生物队列：每 tick 只生成有限几只，避免开局突发时
     *  上百只生物挤在同一帧生成（实体包与区块包在隧道里抢带宽，加剧丢包） */
    private final java.util.ArrayDeque<JsonObject> deferredSpawns = new java.util.ArrayDeque<>();
    /** 待发送的区块包队列（{dim, FullChunkDataPacket}），tick 限速发送防客户端 ANR */
    private final java.util.ArrayDeque<Object[]> pendingChunkPk = new java.util.ArrayDeque<>();
    /** 区块包队列去重键（dim:cx,cz），防止同一区块被原生路径反复排队 */
    private final Set<String> pendingChunkPkKeys = new HashSet<>();
    /** 开局 3x3 优先队列：进服后出生点周围 9 个区块插队最先发送 */
    private final java.util.ArrayDeque<Object[]> priorityChunkPk = new java.util.ArrayDeque<>();
    /** 开局优先区块键（dim:cx,cz），发送后移除 */
    private final Set<String> priorityChunkKeys = new HashSet<>();
    /** 开局突发额度：进服后前 16 个区块（4x4）按每 tick 2 个快速发完，之后转入限速 */
    private int initialBurstRemaining = 0;
    /** 突发开始 tick（进服时刻），用于突发超时兜底 */
    private long burstStartTick = Long.MIN_VALUE / 2;
    /** 上次限速发送区块的 tick；限速期每秒最多 3 个区块 */
    private long lastChunkSendTick = Long.MIN_VALUE / 2;
    /** 限速窗口（秒）与已发送数：跨 tick() 与拦截器两条路径共享额度 */
    private int rateWindowSec = -1;
    private int rateWindowSent = 0;
    /** 玩家上次移动的 tick 与上次参考位置：呆住不动超过 2 秒暂停区块补发 */
    private long lastMoveTick = Long.MIN_VALUE / 2;
    private double lastRefX = Double.NaN, lastRefZ = Double.NaN;
    /** 上次刷新 MOTD 在线人数的 tick：Nukkit 0.14.3 的 QueryRegenerateEvent 只在启动时算一次，之后永远显示 0 */
    private int lastQueryCountTick = Integer.MIN_VALUE / 2;

    /** 玩家呆住不动超过 2 秒（且开局突发已结束）时暂停区块补发，一动就恢复 */
    private boolean chunkSendPaused(int nowTick) {
        if (initialBurstRemaining > 0) return false;
        return nowTick - lastMoveTick > 40;
    }

    /** 切维度后的加速窗口截止 tick：窗口内区块发送限速放宽到 6 个/秒。
     *  下界/末地是空白世界，地形全靠同步，2/秒铺满视距要 40 秒以上，
     *  玩家早就走到未同步区域掉虚空了；窗口结束后回落防手机卡死 */
    private volatile long dimBoostUntilTick = Long.MIN_VALUE / 2;
    /** 限速闸口：平时每秒最多 2 个区块，加速窗口内 6 个/秒，放行返回 true */
    private boolean tryChunkSendSlot(int nowTick) {
        int sec = nowTick / 20;
        if (sec != rateWindowSec) { rateWindowSec = sec; rateWindowSent = 0; }
        int budget = nowTick < dimBoostUntilTick ? 6 : 2;
        if (rateWindowSent >= budget) return false;
        rateWindowSent++;
        lastChunkSendTick = nowTick;
        return true;
    }
    /** drain 补发中：batchDataPacket 会再次触发 DataPacketSendEvent，
     *  该标志让拦截器直接放行（预算已在 drain 处扣除），避免自己拦自己 */
    private boolean inChunkDrain = false;
    /** 是否已成功关闭原生区块缓存（懒执行：世界在 onEnable 之后才加载） */
    private boolean cacheDisabled = false;
    /** 新版本方块登记（dim:x,y,z → 中文名）：0.14 无贴图显示为兜底石头，挖掉时掉命名物品 */
    private final Map<String, String> unknownBlocks = new java.util.concurrent.ConcurrentHashMap<>();
    /** 管理员指令开关与密码（config.yml: admin-enabled / admin-password） */
    private volatile boolean adminEnabled = false;
    private volatile String adminPassword = "";


    /** 对端玩家 id -> 虚拟实体信息 */
    private final Map<String, Virtual> remotePlayers = new LinkedHashMap<>();
    /** 对端生物 key -> 虚拟实体信息（贴图镜像，用于无法实体化的类型） */
    private final Map<String, Virtual> remoteEntities = new LinkedHashMap<>();
    /** 对端生物 key -> 本地真实实体（有 AI、可击杀、有掉落） */
    private final Map<String, Entity> realEntities = new HashMap<>();
    /** 本地真实实体 eid -> 对端 key */
    private final Map<Long, String> realKeys = new HashMap<>();
    /** 对端生物 key -> 上次真实实体被移除/关闭的 tick：冷却期内不再实体化（防生成→清理→再生成死循环） */
    private final Map<String, Long> realRespawnCooldown = new HashMap<>();

    /** Nukkit 0.14 的 getCause() 返回 int 常量，转可读名称用于死亡诊断日志 */
    private static String causeName(int cause) {
        switch (cause) {
            case EntityDamageEvent.CAUSE_ENTITY_ATTACK: return "ENTITY_ATTACK";
            case EntityDamageEvent.CAUSE_PROJECTILE: return "PROJECTILE";
            case EntityDamageEvent.CAUSE_FALL: return "FALL";
            case EntityDamageEvent.CAUSE_SUFFOCATION: return "SUFFOCATION";
            case EntityDamageEvent.CAUSE_VOID: return "VOID";
            case EntityDamageEvent.CAUSE_LAVA: return "LAVA";
            case EntityDamageEvent.CAUSE_FIRE: return "FIRE";
            case EntityDamageEvent.CAUSE_FIRE_TICK: return "FIRE_TICK";
            case EntityDamageEvent.CAUSE_DROWNING: return "DROWNING";
            case EntityDamageEvent.CAUSE_CONTACT: return "CONTACT";
            case EntityDamageEvent.CAUSE_BLOCK_EXPLOSION: return "BLOCK_EXPLOSION";
            case EntityDamageEvent.CAUSE_ENTITY_EXPLOSION: return "ENTITY_EXPLOSION";
            case EntityDamageEvent.CAUSE_LIGHTNING: return "LIGHTNING";
            case EntityDamageEvent.CAUSE_MAGIC: return "MAGIC";
            case EntityDamageEvent.CAUSE_SUICIDE: return "SUICIDE";
            case EntityDamageEvent.CAUSE_CUSTOM: return "CUSTOM";
            default: return "CAUSE#" + cause;
        }
    }
    /** 本地玩家上次广播位置 */
    private final Map<String, double[]> lastPlayerMove = new HashMap<>();
    /** 本地玩家上次所在维度 */
    private final Map<UUID, Integer> localPlayerDims = new HashMap<>();
    /** 玩家死亡时所在维度：重生事件里 level 可能已切走，不能靠"当前维度"判断（下界死亡卡死修复） */
    private final Map<String, Integer> diedDims = new HashMap<>();
    /** 本地生物上次广播位置 */
    private final Map<Long, double[]> lastEntityMove = new HashMap<>();
    /** 传送门冷却（uuid -> 下次可触发的 tick） */
    private final Map<UUID, Long> portalCooldown = new HashMap<>();
    // 防埋日志按 key 限流，避免被埋生物每条同步消息都刷一条警告
    private final Map<String, Long> buriedLogAt = new HashMap<>();
    // 玩家上次防埋挪位记录（名字 -> [tick, 目标y, x, z]）：同目标 3 秒内不重复挪
    private final Map<String, double[]> lastUnbury = new HashMap<>();
    /** 下界世界（Java 端同步区块的目标） */
    private volatile Level netherLevel;
    /** 末地世界（地形由 Java 端真实末地维度同步覆盖；客户端复用下界维度槽渲染）。
     *  static 便于 dimOf 静态方法按关卡身份区分维度。 */
    private static volatile Level endLevel;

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
        REAL_TYPES.put("enderman", "Enderman");
    }

    private static final class Virtual {
        final long eid;
        final int type;
        final String name;
        final UUID uuid;
        double x, y, z;
        float yaw, pitch;
        int dim; // 0=主世界, 1=下界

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
        // 视野距离降为 4：默认 10（21×21=441 区块/人）是设备卡顿主因。
        // 4 → 9×9=81 区块，画面够用，加载量降到 1/5。
        try {
            Server.getInstance().setPropertyInt("view-distance", 4);
            getLogger().info("[BridgeSync] 视野距离已设为 4（原默认 10），减少区块加载");
        } catch (Exception e) {
            getLogger().warning("[BridgeSync] 设置视野距离失败: " + e.getMessage());
        }
        // 区块缓存在 tick 里关（世界在插件启用之后才加载，这里拿不到 Level 实例）
        link = new SyncLink(mode, host, port, "nukkit", this::onSyncMessage, () -> {
            // 链路每次接通都把管理员配置发给 Java 端（/admin 同一开关与密码）
            send(SyncMessage.adminCfg(adminEnabled, adminPassword));
        });
        link.start();
        getServer().getScheduler().scheduleDelayedTask(this::tick, 10);
        // 等默认世界加载完再创建/加载下界世界
        getServer().getScheduler().scheduleDelayedTask(this::ensureNether, 60);
        getLogger().info("BridgeSync 已启用: mode=" + mode + " target=" + host + ":" + port
                + " authority=" + worldAuthority + " states=" + mapper.stateCount());
    }

    @Override
    public void onDisable() {
        if (link != null) link.stop();
    }

    // ====================== 下界世界 ======================

    /** 创建/加载下界世界并打上 NETHER 维度标记（地形由 Java 端同步覆盖） */
    private void ensureNether() {
        try {
            Server server = Server.getInstance();
            if (!server.isLevelGenerated("nether")) {
                Generator.addGenerator(BridgeVoidGen.class, "bridgevoid", Generator.TYPE_INFINITE);
                server.generateLevel("nether", 9527L, BridgeVoidGen.class);
            }
            if (!server.isLevelLoaded("nether")) server.loadLevel("nether");
            Level lv = server.getLevelByName("nether");
            if (lv == null) {
                getLogger().error("下界世界加载失败");
                return;
            }
            if (lv.getDimension() != Level.DIMENSION_NETHER) {
                // 0.14.3 没有 Level.setDimension，用反射把维度标成 NETHER
                java.lang.reflect.Field f = Level.class.getDeclaredField("dimension");
                f.setAccessible(true);
                f.setInt(lv, Level.DIMENSION_NETHER);
            }
            lv.setSpawnLocation(new Vector3(8, 48, 8));
            lv.setTime(Level.TIME_NIGHT);
            lv.stopTime();
            netherLevel = lv;
            getLogger().info("下界世界已就绪: dimension=" + lv.getDimension());
            // 握手时下界可能还没就绪，初始下界区块会被丢弃 → 就绪后请求 Java 重推
            send(SyncMessage.dimSync(1));
        } catch (Exception e) {
            getLogger().error("下界世界创建失败: " + e.getMessage());
        }
    }

    /** 创建/加载末地世界并打上维度标记（地形由 Java 端真实末地维度同步覆盖） */
    private void ensureEnd() {
        try {
            Server server = Server.getInstance();
            if (!server.isLevelGenerated("end")) {
                Generator.addGenerator(BridgeVoidGen.class, "bridgevoid", Generator.TYPE_INFINITE);
                server.generateLevel("end", 9528L, BridgeVoidGen.class);
            }
            if (!server.isLevelLoaded("end")) server.loadLevel("end");
            Level lv = server.getLevelByName("end");
            if (lv == null) {
                getLogger().error("末地世界加载失败");
                return;
            }
            if (lv.getDimension() != Level.DIMENSION_NETHER) {
                // 0.14.3 客户端没有第三维度，复用下界维度槽渲染，用反射改维度标记
                java.lang.reflect.Field f = Level.class.getDeclaredField("dimension");
                f.setAccessible(true);
                f.setInt(lv, Level.DIMENSION_NETHER);
            }
            lv.setSpawnLocation(new Vector3(8, 48, 8));
            lv.setTime(Level.TIME_NIGHT);
            lv.stopTime();
            endLevel = lv;
            getLogger().info("末地世界已就绪");
            // 就绪后请求 Java 端重推末地落点地形
            send(SyncMessage.dimSync(2));
        } catch (Exception e) {
            getLogger().error("末地世界创建失败: " + e.getMessage());
        }
    }

    private Level levelOf(int dim) {
        if (dim == 1) return netherLevel;
        if (dim == 2) return endLevel;
        return Server.getInstance().getDefaultLevel();
    }

    private static int dimOf(Level lv) {
        if (lv == null) return 0;
        // endLevel 与 netherLevel 的维度标记都是 NETHER（0.14 客户端没有第三维度），
        // 用关卡身份区分：先比对末地，再比对下界
        if (lv == endLevel) return 2;
        return lv.getDimension() == Level.DIMENSION_NETHER ? 1 : 0;
    }

    /** 玩家切维度后：把同维度的镜像（Java 玩家/生物）重新发一份 */
    private void resendMirrorsTo(Player p) {
        int dim = dimOf(p.getLevel());
        // 在线列表是全局的：先补列表项（机器人常驻，玩家后进服时列表里必须有它），
        // 再补同维度实体
        if (!remotePlayers.isEmpty()) {
            p.dataPacket(buildPlayerListAddAll());
        }
        for (Virtual v : remotePlayers.values()) {
            if (v.dim == dim) p.dataPacket(buildAddPlayer(v));
        }
        for (Virtual v : remoteEntities.values()) {
            if (v.dim == dim) p.dataPacket(buildAddEntity(v));
        }
    }

    /** 本地玩家切换维度：通知对端 + 重发镜像 + 开启区块加速窗口 */
    private void onLocalDimChanged(Player p, int dim) {
        send(SyncMessage.playerDim(p.getUniqueId().toString(), dim));
        resendMirrorsTo(p);
        if (dim != 0) {
            // 进入空白世界（下界/末地）：20 秒内区块发送放宽到 6 个/秒，
            // 让玩家周围地形尽快铺满；同时把待发送队列里其他维度的区块
            // 排后（pickNextChunk 已按维度优先），避免抢额度
            dimBoostUntilTick = Server.getInstance().getTick() + 400L;
        }
        getLogger().info(p.getName() + " 切换维度 -> " + (dim == 1 ? "下界" : dim == 2 ? "末地" : "主世界"));
    }

    /** 玩家所在区块 key（含维度） */
    private static String chunkKey(int dim, double x, double z) {
        return dim + ":" + ((int) Math.floor(x) >> 4) + "," + ((int) Math.floor(z) >> 4);
    }

    /** 防掉虚空：下界/末地是空白世界，地形靠 Java 端渐进同步。玩家走到
     *  尚未同步的区块时脚下是空气，会直接掉进虚空（日志实证：进下界后
     *  从 y=58 一路掉到 y=-40 摔出世界）。此地每 tick 检查：玩家所在
     *  区块尚未同步时，把玩家悬停在进入时的 y 上（保留水平移动），
     *  地形同步到位后自动恢复重力。 */
    private final Map<java.util.UUID, Double> voidHoverY = new HashMap<>();
    private void tickVoidGuard() {
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            int dim;
            try { dim = dimOf(p.getLevel()); } catch (Exception ignored) { continue; }
            if (dim == 0) { voidHoverY.remove(p.getUniqueId()); continue; }
            if (syncedChunks.contains(chunkKey(dim, p.getX(), p.getZ()))) {
                voidHoverY.remove(p.getUniqueId());
                continue;
            }
            // 未同步区块：悬停。y<10 说明已经掉进虚空（如重登），拉到 y=45 等地形
            double hover = Math.max(p.getY(), 45.0);
            Double prev = voidHoverY.put(p.getUniqueId(), hover);
            if (prev == null || Math.abs(prev - p.getY()) > 0.01) {
                p.setMotion(new cn.nukkit.math.Vector3(0, 0, 0));
                p.teleportImmediate(new cn.nukkit.level.Location(p.getX(), hover, p.getZ(),
                        p.getYaw(), p.getPitch(), p.getLevel()));
            }
        }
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
                        + "sync-radius: 3          # 初次地形同步半径（区块）\n"
                        + "admin-enabled: true      # 管理员指令开关：true 后玩家可用 /admin <密码> 升级管理员\n"
                        + "admin-password: 123456  # /admin 密码（开启后务必修改）\n";
                Files.write(cfg.toPath(), def.getBytes(StandardCharsets.UTF_8));
            }
            boolean sawAdminEnabled = false, sawAdminPassword = false;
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
                else if (k.equals("admin-enabled")) { adminEnabled = v.equalsIgnoreCase("true"); sawAdminEnabled = true; }
                else if (k.equals("admin-password")) { adminPassword = v; sawAdminPassword = true; }
            }
            // 老配置文件没有管理员两键时补上默认值（默认开启，密码 123456）
            if (!sawAdminEnabled || !sawAdminPassword) {
                StringBuilder add = new StringBuilder();
                if (!sawAdminEnabled) add.append("admin-enabled: true      # 管理员指令开关：true 后玩家可用 /admin <密码> 升级管理员\n");
                if (!sawAdminPassword) add.append("admin-password: 123456  # /admin 密码（开启后务必修改）\n");
                String cur = new String(Files.readAllBytes(cfg.toPath()), StandardCharsets.UTF_8);
                Files.write(cfg.toPath(), (cur + add.toString()).getBytes(StandardCharsets.UTF_8));
                getLogger().info("配置文件已补充管理员指令默认项（默认开启）");
            }
        } catch (Exception e) {
            getLogger().warning("读取配置失败，使用默认值: " + e.getMessage());
        }
    }

    // ====================== 原生动物简单 AI（空闲闲逛 + 受击逃跑）======================

    /** 单次移动任务：朝目标点走，到达或超时即停 */
    private static final class MobAI {
        double targetX, targetZ;
        double speed;       // 每步（0.25 秒）移动格数
        long expireTick;
        boolean active;
    }

    private final Map<Long, MobAI> mobAI = new HashMap<>();
    private final Map<Long, Long> nextWanderAt = new HashMap<>();

    /** 空闲决策间隔：每 5 秒（100 tick）决定移动一次 */
    private static final long WANDER_INTERVAL_TICKS = 100;

    /**
     * 原生动物 AI（0.14 的 Nukkit 动物没有自带行为）：
     * 空闲时每隔几秒随机朝一个方向走 2~4 格；被玩家打一下就随机朝某个方向
     * 逃约 4 格。真实镜像生物由 Java 端驱动位置，不参与本端 AI。
     */
    private void tickMobAI(long now) {
        Level lv = levelOf(0);
        if (lv == null) return;
        java.util.concurrent.ThreadLocalRandom r = java.util.concurrent.ThreadLocalRandom.current();
        for (Entity e : lv.getEntities()) {
            if (e.closed || (e instanceof Player)) continue;
            if (!(e instanceof EntityPig || e instanceof EntitySheep
                    || e instanceof EntityCow || e instanceof EntityChicken)) continue;
            if (realKeys.containsKey(e.getId())) continue;
            long eid = e.getId();
            MobAI ai = mobAI.get(eid);
            if (ai != null && ai.active) {
                double dx = ai.targetX - e.getX(), dz = ai.targetZ - e.getZ();
                double dist = Math.sqrt(dx * dx + dz * dz);
                if (dist < 0.3 || now > ai.expireTick) {
                    ai.active = false;
                    nextWanderAt.put(eid, now + WANDER_INTERVAL_TICKS);
                    continue;
                }
                double step = Math.min(ai.speed, dist);
                double nx = e.getX() + dx / dist * step;
                double nz = e.getZ() + dz / dist * step;
                int bx = (int) Math.floor(nx), bz = (int) Math.floor(nz);
                int by = e.getFloorY();
                // 前方脚+头是实心方块就停下，别撞墙
                if (isSolidAt(lv, bx, by, bz) || isSolidAt(lv, bx, by + 1, bz)) {
                    ai.active = false;
                    nextWanderAt.put(eid, now + WANDER_INTERVAL_TICKS);
                    continue;
                }
                // 目标区块尚未从 Java 同步时不移动：走进未同步区块后客户端没有
                // 那里的地形，贴图和碰撞箱从此分家（"打不到猪"的根因之一）
                if (!syncedChunks.contains("0:" + (bx >> 4) + "," + (bz >> 4))) {
                    ai.active = false;
                    nextWanderAt.put(eid, now + WANDER_INTERVAL_TICKS);
                    continue;
                }
                int topY = lv.getHighestBlockAt(bx, bz);
                // 目标列有高出脚底 1 格以上的实心方块（树冠、高墙）时视为障碍：
                // 否则下面的 groundY 会算到树顶，动物被一步瞬移上去，
                // 表现为"被打一下就往上飞、卡在树顶下不来"
                if (topY >= by + 2) {
                    ai.active = false;
                    nextWanderAt.put(eid, now + WANDER_INTERVAL_TICKS);
                    continue;
                }
                // 水面不作为行走地面：扫到实心会把动物按进水底，直接视为障碍停下
                Block topB = lv.getBlock(new Vector3(bx, topY, bz));
                if (topB != null && (topB.getId() == 8 || topB.getId() == 9
                        || topB.getId() == 10 || topB.getId() == 11)) {
                    ai.active = false;
                    nextWanderAt.put(eid, now + WANDER_INTERVAL_TICKS);
                    continue;
                }
                // 从最高非空气方块往下找第一个实心方块（跳过草丛/花等非实心装饰），
                // 否则动物会被抬到草丛上方，表现为"踩草蹦迪"
                int groundY = topY + 1;
                while (groundY > 2 && !isSolidAt(lv, bx, groundY - 1, bz)) groundY--;
                if (groundY <= 1 || groundY > 126) {
                    ai.active = false;
                    continue;
                }
                // 兜底：目标地面比当前脚底高出 1 格以上时绝不瞬移上去，直接停下
                if (groundY > e.getY() + 1.0) {
                    ai.active = false;
                    nextWanderAt.put(eid, now + WANDER_INTERVAL_TICKS);
                    continue;
                }
                // 平地行走保持原高度：与脚下高度差 1 格以内不改变 Y，
                // 避免每步瞬移到"重新计算的地面"造成反复弹跳
                double ny = Math.abs(groundY - e.getY()) <= 1.0 ? e.getY() : groundY;
                // 朝向对准移动方向：不转头的话，动物面朝原方向往反方向挪，
                // 看起来就像"一直在往后跳"
                float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
                // 不用 teleport()：它带区块加载检查等副作用且每步瞬移，
                // 客户端表现为一跳一跳。直接设置位置并广播移动包。
                e.setPositionAndRotation(new Vector3(nx, ny, nz), yaw, 0);
                e.setMotion(new Vector3(0, 0, 0)); // 清掉击退等残留速度，防止客户端运动插值把贴图甩飞
                broadcastMoveReal(e, nx, ny, nz, yaw, 0, 0);
                continue;
            }
            // 空闲：每 5 秒决定移动一次，随机闲逛 2~4 格
            Long next = nextWanderAt.get(eid);
            if (next == null) {
                nextWanderAt.put(eid, now + WANDER_INTERVAL_TICKS);
                continue;
            }
            if (now < next) continue;
            double ang = r.nextDouble() * Math.PI * 2;
            double d = 2 + r.nextDouble() * 2;
            MobAI nai = new MobAI();
            nai.targetX = e.getX() + Math.cos(ang) * d;
            nai.targetZ = e.getZ() + Math.sin(ang) * d;
            nai.speed = 0.3;
            nai.expireTick = now + 200;
            nai.active = true;
            mobAI.put(eid, nai);
        }
        // 定期清理已不存在实体的 AI 状态
        if (now % 200 == 0) {
            Set<Long> alive = new HashSet<>();
            for (Entity e : lv.getEntities()) alive.add(e.getId());
            mobAI.keySet().removeIf(id -> !alive.contains(id));
            nextWanderAt.keySet().removeIf(id -> !alive.contains(id));
        }
    }

    // ====================== 本端事件 → 对端 ======================

    /**
     * 单一地形来源：拦截 Nukkit 原生区块包。客户端只允许收到 Java 端同步的地形，
     * 否则两套生成器地形打架——树木换位置、客户端与服务端碰撞不一致导致
     * 「踩草地被弹起两格→掉落→再弹起」死循环。未同步的区块拦截后由
     * 每秒例行任务向 Java 端补推；已同步的区块（含本插件自己的广播）放行。
     */
    @EventHandler
    public void onPacketSend(DataPacketSendEvent e) {
        if (!(e.getPacket() instanceof FullChunkDataPacket)) return;
        if (inChunkDrain) return; // drain 补发已扣预算，直接放行
        FullChunkDataPacket pk = (FullChunkDataPacket) e.getPacket();
        int dim;
        try {
            dim = dimOf(e.getPlayer().getLevel());
        } catch (Exception ignored) { return; }
        if (syncedChunks.contains(dim + ":" + pk.chunkX + "," + pk.chunkZ)) {
            // 已同步的区块放行，但同样要过限速闸口：Nukkit 原生发送（per-tick 限速
            // 高达 20 个/秒）不能绕开「每秒最多 2 个」的客户端节奏
            int nowTick = Server.getInstance().getTick();
            String k = dim + ":" + pk.chunkX + "," + pk.chunkZ;
            boolean isPriority = priorityChunkKeys.contains(k);
            if (initialBurstRemaining > 0) {
                // 突发额度保留给出生点 3x3：非优先区块排队，防止预排队块抢光额度
                if (!isPriority) {
                    e.setCancelled(true);
                    if (pendingChunkPkKeys.add(k)) {
                        pendingChunkPk.add(new Object[]{dim, pk});
                    }
                    return;
                }
                initialBurstRemaining--;
                priorityChunkKeys.remove(k);
                return;
            }
            priorityChunkKeys.remove(k);
            if (nowTick - lastChunkSendTick >= 5 && tryChunkSendSlot(nowTick)) {
                return;
            }
            // 超出预算：拦截并排队，稍后由 tick 限速补发（去重防重复排队）
            e.setCancelled(true);
            if (pendingChunkPkKeys.add(k)) {
                if (priorityChunkKeys.contains(k)) {
                    priorityChunkPk.add(new Object[]{dim, pk});
                } else {
                    pendingChunkPk.add(new Object[]{dim, pk});
                }
            }
            return;
        }
        e.setCancelled(true);
        // 客户端要的区块还没同步：排队限速向 Java 补齐（去重），实现线性加载
        String reqKey = dim + ":" + pk.chunkX + "," + pk.chunkZ;
        if (pendingChunkReqKeys.add(reqKey)) {
            pendingChunkReqs.add(new int[]{dim, pk.chunkX, pk.chunkZ});
        }
    }

    @EventHandler
    public void onPlayerLogin(PlayerLoginEvent e) {
        // 突发与 4x4 优先标记必须在登录事件就武装：Nukkit 的出生点区块发送
        // （sendNextChunk）在 PlayerJoinEvent 之前就开始，晚了会被限速拖慢
        Player p = e.getPlayer();
        int dim = dimOf(p.getLevel());
        initialBurstRemaining = 9;
        burstStartTick = Server.getInstance().getTick();
        lastMoveTick = Server.getInstance().getTick();
        lastRefX = Double.NaN; lastRefZ = Double.NaN;
        priorityChunkKeys.clear();
        int scx = p.getFloorX() >> 4, scz = p.getFloorZ() >> 4;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 2; dz++) {
                priorityChunkKeys.add(dim + ":" + (scx + dx) + "," + (scz + dz));
            }
        }
        requeuePriorityChunks();
    }

    /** 每 tick 最多生成 3 只挂起生物：摊平开局突发的实体包洪峰 */
    private void tickDeferredSpawns() {
        for (int i = 0; i < 3 && !deferredSpawns.isEmpty(); i++) {
            JsonObject pm = deferredSpawns.pollFirst();
            handleSyncMessage(pm);
        }
    }

    /** 把普通队列里已排队的 4x4 优先区块搬回优先队列（登录阶段可能已排队） */
    private void requeuePriorityChunks() {
        java.util.Iterator<Object[]> qit = pendingChunkPk.iterator();
        while (qit.hasNext()) {
            Object[] item = qit.next();
            int d = (Integer) item[0];
            FullChunkDataPacket qk = (FullChunkDataPacket) item[1];
            if (priorityChunkKeys.contains(d + ":" + qk.chunkX + "," + qk.chunkZ)) {
                priorityChunkPk.add(item);
                qit.remove();
            }
        }
    }

    /** 按维度:区块键从两个待发队列里取出区块包（跨维度传送前直发用），取不到返回 null */
    private FullChunkDataPacket takeQueuedChunk(String key) {
        FullChunkDataPacket out = takeFromChunkDeque(priorityChunkPk, key);
        if (out == null) out = takeFromChunkDeque(pendingChunkPk, key);
        return out;
    }

    private FullChunkDataPacket takeFromChunkDeque(java.util.ArrayDeque<Object[]> dq, String key) {
        java.util.Iterator<Object[]> it = dq.iterator();
        while (it.hasNext()) {
            Object[] item = it.next();
            FullChunkDataPacket pk = (FullChunkDataPacket) item[1];
            if (((Integer) item[0] + ":" + pk.chunkX + "," + pk.chunkZ).equals(key)) {
                it.remove();
                return pk;
            }
        }
        return null;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        int dim = dimOf(p.getLevel());
        if (dim == 1) {
            // 存档位置在下界（上次退出时人在下界）：0.14 客户端登录时总是主世界
            // 状态，走"切下界→再切回"会来回切换卡死加载界面。直接放回主世界
            // 出生点，客户端从头到尾都在主世界，想进下界走门（已验证全通）
            Level ow = Server.getInstance().getDefaultLevel();
            Vector3 spawn = ow.getSpawnLocation();
            p.teleportImmediate(new Location(spawn.getX(), spawn.getY(), spawn.getZ(), 0, 0, ow));
            p.setDimension();
            localPlayerDims.put(p.getUniqueId(), 0);
            dim = 0;
            getLogger().info("[BridgeSync] 玩家存档在下界，已直接放回主世界出生点（避免维度来回切换卡死）");
        }
        localPlayerDims.put(p.getUniqueId(), dim);
        send(SyncMessage.withDim(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                p.getX(), p.getY(), p.getZ(), (float) p.getYaw(), (float) p.getPitch(), (float) p.getHealth()), dim));
        // 把已缓存的对端同维度虚拟玩家/实体补给新加入的玩家
        for (Virtual v : remotePlayers.values()) {
            if (v.dim == dim) p.dataPacket(buildAddPlayer(v));
        }
        // 玩家列表是客户端全局的，把所有 Java 玩家镜像补进列表
        if (!remotePlayers.isEmpty()) {
            PlayerListPacket lp = new PlayerListPacket();
            lp.type = PlayerListPacket.TYPE_ADD;
            lp.entries = new PlayerListPacket.Entry[remotePlayers.size()];
            int i = 0;
            for (Virtual v : remotePlayers.values()) {
                lp.entries[i++] = new PlayerListPacket.Entry(v.uuid, v.eid, v.name, listSkin());
            }
            p.dataPacket(lp);
        }
        for (Virtual v : remoteEntities.values()) {
            if (v.dim == dim) p.dataPacket(buildAddEntity(v));
        }
        // 登录出生点可能已被此前覆盖的地形掩埋（保存的坐标是旧地形下的），
        // 等区块加载完成后检查一次
        getServer().getScheduler().scheduleDelayedTask(() -> {
            if (p.isOnline()) checkUnbury(p);
        }, 30);
        // 开局先同步出生点 3x3（radius=1，9 个区块），保证玩家落地有地形可站；
        // 其余区块由客户端按需请求，经限速队列线性向 Java 补齐（最多 2 个/秒），
        // 避免进服瞬间洪泛
        send(SyncMessage.withDim(SyncMessage.syncRequest(1, p.getFloorX() >> 4, p.getFloorZ() >> 4, false), dim));
        // 突发与优先标记已在 PlayerLoginEvent 武装；此处把登录到进服之间
        // 新排队的 3x3 区块搬回优先队列（兜底）
        requeuePriorityChunks();
    }

    /** 在下界死亡的玩家重生后拉回主世界出生点（0.14.3 原生重生逻辑不处理跨维度） */
    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        // 用死亡时记录的维度判断：重生事件触发时 level 可能已被原版切走或时序错位，
        // 靠"当前所在维度"判断会漏掉下界死亡 → 玩家永远卡在下界回不来（2026-12-30 用户报告）
        String pid = p.getUniqueId().toString();
        Integer diedDim = diedDims.remove(pid);
        // 只信死亡时记录的维度：登录流程也会触发 Respawn 事件（0.14 客户端进服
        // 会发 respawn），此时没有死亡记录却按"当前维度"兜底，会把存档在下界的
        // 玩家误判成"下界死亡"送回主世界——客户端先收切下界包又被拽回主世界，
        // 来回切换卡死在加载界面（2026-12-31 用户报告）
        if (diedDim == null) return;
        if (diedDim != 1) return;
        getServer().getScheduler().scheduleDelayedTask(() -> {
            if (!p.isOnline()) return;
            Level ow = Server.getInstance().getDefaultLevel();
            Vector3 spawn = ow.getSpawnLocation();
            // 走跨维度传送通道（维度包+突发重武装+镜像刷新），裸 teleportImmediate
            // 不发 ChangeDimensionPacket，客户端会卡在旧维度视图
            teleportLocalCrossDim(p, 0, spawn.getX(), spawn.getY(), spawn.getZ());
            getLogger().info("[BridgeSync] 下界死亡玩家 " + p.getName() + " 已送回主世界出生点");
        }, 10);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        lastPlayerMove.remove(p.getUniqueId().toString());
        send(SyncMessage.playerQuit(p.getUniqueId().toString()));
        // 玩家全部退出后清空所有生物与掉落物：存档里不再残留一批，
        // 下次进服开局只靠补充逻辑立即刷 1 只，不会一上来就四五只
        getServer().getScheduler().scheduleDelayedTask(() -> {
            if (!Server.getInstance().getOnlinePlayers().isEmpty()) return;
            clearAllMobs();
        }, 10);
    }

    /** 清空所有世界的动物、掉落物与镜像，并重置补充计时（下次进服立即补 1 只） */
    private void clearAllMobs() {
        deferredSpawns.clear(); // 无人在线时不再分帧生成，避免凭空刷怪
        List<Entity> toRemove = new ArrayList<>();
        for (Level lv : Server.getInstance().getLevels().values()) {
            for (Entity ent : lv.getEntities()) {
                if (ent instanceof Player || ent.closed) continue;
                if (ent instanceof EntityPig || ent instanceof EntitySheep
                        || ent instanceof EntityCow || ent instanceof EntityChicken
                        || ent instanceof EntityItem) {
                    toRemove.add(ent);
                }
            }
        }
        for (Entity ent : toRemove) {
            String key = realKeys.remove(ent.getId());
            if (key != null) {
                realEntities.remove(key);
                send(SyncMessage.entityDespawn(key));
            } else {
                send(SyncMessage.entityDespawn("nukkit:" + ent.getId()));
            }
            lastEntityMove.remove(ent.getId());
            broadcastRemoveEntity(ent); // 通知客户端删贴图
            try { ent.close(); } catch (Exception ignored) {}
        }
        // 贴图镜像从客户端移除
        for (Virtual v : remoteEntities.values()) {
            RemoveEntityPacket pk = new RemoveEntityPacket();
            pk.eid = v.eid;
            broadcast(pk, v.dim);
        }
        remoteEntities.clear();
        // Java 端原体全部清空（无掉落）
        send(SyncMessage.clearMobs());
        // 重置补充计时：下次进服立即补 1 只
        lastSpawnByType.clear();
        onlineAnimalTicks = 0;
        // 新客户端进来本地没有任何区块，同步记录必须清空按新会话重发；
        // 否则下界等维度的区块被旧记录拦住，客户端卡在加载界面（2026-12-31 用户报告）
        syncedChunks.clear();
        requestedChunks.clear();
        chunkFailCounts.clear();
        getLogger().info("[BridgeSync] 玩家全部退出，已清理生物/掉落物 " + toRemove.size() + " 个");
    }

    @EventHandler
    public void onChat(PlayerChatEvent e) {
        // DIAG: 聊天 "plist" 触发三种列表包发送路径对照
        if ("plist".equals(e.getMessage())) {
            Virtual v = null;
            for (Virtual vv : remotePlayers.values()) { v = vv; break; }
            if (v != null) {
                Player p = e.getPlayer();
                PlayerListPacket a = buildPlayerListAdd(v);
                p.dataPacket(a);
                getLogger().info("[DIAG-chat] dataPacket 已调用");
                PlayerListPacket b = buildPlayerListAdd(v);
                p.batchDataPacket(b);
                getLogger().info("[DIAG-chat] batchDataPacket 已调用");
                PlayerListPacket c = buildPlayerListAdd(v);
                getServer().getScheduler().scheduleDelayedTask(() -> {
                    p.dataPacket(c);
                    getLogger().info("[DIAG-chat] 延迟 dataPacket 已调用");
                }, 10);
            } else {
                getLogger().info("[DIAG-chat] 无远程玩家");
            }
        }
        send(SyncMessage.chat(e.getPlayer().getName(), e.getMessage()));
    }

    /** 基岩玩家死亡 → 死亡消息同步给 Java 端（本端由 Nukkit 原生广播） */
    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent e) {
        try {
            // 记录死亡维度，供重生时判断是否需要跨维度送回（下界死亡卡死修复）
            diedDims.put(e.getEntity().getUniqueId().toString(), dimOf(e.getEntity().getLevel()));
            String text = e.getDeathMessage() != null ? e.getDeathMessage().toString() : e.getEntity().getName() + " died";
            send(SyncMessage.death(text));
        } catch (Exception ignored) {}
    }

    // ====================== 远距离攻击补丁 ======================

    /**
     * 原版核心处理攻击包时只放行 8 格内的目标（canInteract 8.0，还有朝向投影检查），
     * 超出直接取消伤害事件——表现为"生物走远一点就打不到，点了没反应"。
     * 这里补一条长距攻击通道：客户端点了谁就打谁，上限放宽到 20 格。
     * 8 格内仍走原版路径（原版伤害表更精确），这里只补 8~20 格的空档，不会重复扣血。
     */
    private static final double EXTENDED_ATTACK_REACH = 20.0;

    @EventHandler
    public void onPacketReceive(DataPacketReceiveEvent e) {
        if (!(e.getPacket() instanceof InteractPacket)) return;
        InteractPacket pk = (InteractPacket) e.getPacket();
        Player damager = e.getPlayer();
        if (damager == null || !damager.isAlive() || !damager.loggedIn) return;
        if (pk.action != InteractPacket.ACTION_RIGHT_CLICK
                && pk.action != InteractPacket.ACTION_LEFT_CLICK) return;
        // 跨端 PVP：目标是 Java 玩家镜像（Virtual，不是本端实体）→ 伤害转发给 Java 端
        for (Virtual v : remotePlayers.values()) {
            if (v.eid != pk.target) continue;
            float dmg = attackDamageOf(damager.getInventory().getItemInHand());
            send(SyncMessage.damage(v.uuid.toString(), damager.getUniqueId().toString(), dmg));
            // 受击动画：镜像不是本端实体，原版不会播受击闪红，手动补发
            // EntityEventPacket(HURT_ANIMATION)，否则 Java 玩家被打掉血却毫无反馈
            EntityEventPacket hurt = new EntityEventPacket();
            hurt.eid = v.eid;
            hurt.event = EntityEventPacket.HURT_ANIMATION;
            broadcast(hurt, v.dim);
            getLogger().info("[BridgeSync] PVP " + damager.getName() + " -> Java:" + v.name
                    + " dmg=" + dmg);
            return;
        }
        Entity target = damager.getLevel().getEntity(pk.target);
        if (target == null || !target.isAlive() || target instanceof Player
                || target instanceof EntityItem || target instanceof EntityArrow) return;
        // 只对动物和末影人生效
        if (!(target instanceof EntityPig || target instanceof EntitySheep
                || target instanceof EntityCow || target instanceof EntityChicken
                || target instanceof BridgeEnderman)) return;
        double distSq = damager.distanceSquared(target);
        if (distSq <= 64.0 || distSq > EXTENDED_ATTACK_REACH * EXTENDED_ATTACK_REACH) return;
        float dmg = attackDamageOf(damager.getInventory().getItemInHand());
        float before = target.getHealth();
        target.attack(new EntityDamageByEntityEvent(damager, target,
                EntityDamageEvent.CAUSE_ENTITY_ATTACK, dmg));
        getLogger().info("[BridgeSync] 长距攻击 " + target.getName() + " dmg=" + dmg
                + " 距离=" + String.format("%.1f", Math.sqrt(damager.distanceSquared(target)))
                + " 血量 " + before + " -> " + target.getHealth());
    }

    /** 简化版攻击伤害：剑 5、工具 2、空手 1（原版 8 格内走核心的精确伤害表） */
    private static float attackDamageOf(Item held) {
        if (held == null) return 1.0f;
        switch (held.getId()) {
            case 268: case 272: case 267: case 283: case 276: return 5.0f; // 各材质剑
            default: return held.isTool() ? 2.0f : 1.0f;
        }
    }

    // ====================== 管理员指令系统 ======================

    /** 常用方块名 → 0.14 方块 id（/setblock 用） */
    private static final Map<String, Integer> BLOCK_NAMES = new HashMap<>();
    static {
        int[] ids = {1,2,3,4,5,7,12,13,14,15,16,17,20,21,24,35,37,38,41,42,46,47,48,
            49,50,54,56,57,58,61,79,80,82,87,88,89,121};
        String[] names = {"stone","grass","dirt","cobblestone","planks","bedrock","sand","gravel",
            "gold_ore","iron_ore","coal_ore","log","glass","lapis_ore","sandstone","wool",
            "yellow_flower","rose","gold_block","iron_block","tnt","bookshelf","mossy_cobblestone",
            "obsidian","torch","chest","diamond_ore","diamond_block","crafting_table","furnace",
            "ice","snow_block","clay","netherrack","soul_sand","glowstone","end_stone"};
        for (int i = 0; i < names.length && i < ids.length; i++) BLOCK_NAMES.put(names[i], ids[i]);
    }

    @EventHandler
    public void onCommand(PlayerCommandPreprocessEvent e) {
        String msg = e.getMessage().trim();
        if (!msg.startsWith("/")) return;
        String[] parts = msg.substring(1).split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) return;
        String cmd = parts[0].toLowerCase();
        Player p = e.getPlayer();

        if (cmd.equals("admin")) {
            e.setCancelled(true);
            if (!adminEnabled) {
                p.sendMessage("§c管理员功能未开启（config.yml 里 admin-enabled 改为 true 并重启）");
                return;
            }
            if (parts.length < 2 || !parts[1].equals(adminPassword)) {
                p.sendMessage("§c密码错误");
                getLogger().warning(p.getName() + " 尝试 /admin 密码失败");
                return;
            }
            p.setOp(true);
            p.sendMessage("§a密码正确，你已成为管理员，可用 /tp /gamemode /setblock");
            getLogger().info(p.getName() + " 通过 /admin 升级为管理员");
            return;
        }

        if (cmd.equals("craft")) {
            e.setCancelled(true);
            if (parts.length < 2) {
                p.sendMessage("§c用法: /craft <配方名或序号>，/crafts 查看全部配方");
                return;
            }
            CraftRecipe r = findRecipe(parts[1]);
            if (r == null) { p.sendMessage("§c没有这个配方，/crafts 查看全部"); return; }
            // 统计背包材料（带自定义名字的物品不算材料，防止误扣）
            Map<String, Integer> have = new HashMap<>();
            for (Item it : p.getInventory().getContents().values()) {
                if (it == null || it.getId() == 0 || it.hasCustomName()) continue;
                String k = it.getId() + ":" + it.getDamage() + ":";
                have.merge(k, it.getCount(), Integer::sum);
            }
            StringBuilder lack = new StringBuilder();
            for (Item need : r.inputs) {
                String k = need.getId() + ":" + need.getDamage() + ":";
                int h = have.getOrDefault(k, 0);
                if (h < need.getCount()) {
                    if (lack.length() > 0) lack.append("、");
                    lack.append(itemNameCn(need.getId())).append(" ").append(h).append("/").append(need.getCount());
                }
            }
            if (lack.length() > 0) { p.sendMessage("§c材料不够，缺: " + lack); return; }
            // 扣材料（先收集清空槽位，避免遍历时改背包）
            int[] needLeft = new int[r.inputs.length];
            for (int i = 0; i < r.inputs.length; i++) needLeft[i] = r.inputs[i].getCount();
            List<Integer> clearSlots = new ArrayList<>();
            for (Map.Entry<Integer, Item> en : p.getInventory().getContents().entrySet()) {
                Item it = en.getValue();
                if (it == null || it.getId() == 0 || it.hasCustomName()) continue;
                for (int i = 0; i < r.inputs.length; i++) {
                    if (needLeft[i] <= 0) continue;
                    Item need = r.inputs[i];
                    if (need.getId() == it.getId() && need.getDamage() == it.getDamage()) {
                        int take = Math.min(needLeft[i], it.getCount());
                        needLeft[i] -= take;
                        it.setCount(it.getCount() - take);
                        if (it.getCount() <= 0) clearSlots.add(en.getKey());
                    }
                }
            }
            for (int slot : clearSlots) p.getInventory().setItem(slot, Item.get(0));
            p.getInventory().addItem(r.output.clone());
            p.sendMessage("§a合成成功: " + r.name);
            return;
        }

        if (cmd.equals("crafts")) {
            e.setCancelled(true);
            p.sendMessage("§e=== 合成配方（/craft 序号或名字，直接从背包扣料）===");
            for (int i = 0; i < RECIPES.size(); i++) {
                CraftRecipe r = RECIPES.get(i);
                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < r.inputs.length; j++) {
                    Item n = r.inputs[j];
                    String cn = n.hasCustomName() ? n.getCustomName() : itemNameCn(n.getId());
                    sb.append(cn).append("x").append(n.getCount());
                    if (j < r.inputs.length - 1) sb.append(" + ");
                }
                p.sendMessage("§f" + (i + 1) + ". " + r.name + " §7= " + sb);
            }
            return;
        }

        boolean isAdminCmd = cmd.equals("tp") || cmd.equals("gamemode") || cmd.equals("setblock")
                || cmd.equals("fill") || cmd.equals("give") || cmd.equals("ban");
        if (!isAdminCmd) return;
        e.setCancelled(true);
        if (!p.isOp()) {
            p.sendMessage("§c需要管理员权限，先用 /admin <密码> 升级");
            return;
        }
        if (cmd.equals("tp")) handleTp(p, parts);
        else if (cmd.equals("gamemode")) handleGamemode(p, parts);
        else if (cmd.equals("fill")) handleFill(p, parts);
        else if (cmd.equals("give")) handleGive(p, parts);
        else if (cmd.equals("ban")) handleBan(p, parts);
        else handleSetblock(p, parts);
    }

    /** 把本地基岩玩家切到目标维度指定坐标（立即传送+维度包+区块突发重新武装，等价 DIM_READY 流程） */
    private void teleportLocalCrossDim(Player p, int dim, double x, double y, double z) {
        if (dim == 2 && endLevel == null) ensureEnd(); // 末地按需加载
        Level target = levelOf(dim);
        if (target == null) return;
        // 2026-12-30 用户指令：落点区块直发客户端（绕过限速队列），客户端先有脚下
        // 地形再收到 MOVE 传送包，不会先掉虚空。Java 端 DIM_TRAVEL 现在只先推落点 1 块，
        // 这里通常能在队列里拿到；拿不到但已同步过就从 Level 重建。
        // 2026-12-30 修正：直发改到 setDimension() 之后。0.14 的 FullChunkDataPacket
        // 没有维度字段，客户端按「当前维度」缓存区块——切换维度前直发，真实客户端
        // 会把下界区块写进主世界缓存，维度切换后卡死在「生成地形」加载界面
        // （14:18 YUMAN 实证：直发后 89 秒零区块请求；探针无维度状态机测不出）。
        int ncx = ((int) x) >> 4, ncz = ((int) z) >> 4;
        String landKey = dim + ":" + ncx + "," + ncz;
        boolean directSent = false;
        FullChunkDataPacket landPk = takeQueuedChunk(landKey);
        if (landPk == null && syncedChunks.contains(landKey)) {
            BaseFullChunk c = target.getChunk(ncx, ncz, false);
            if (c != null) {
                landPk = new FullChunkDataPacket();
                landPk.chunkX = ncx; landPk.chunkZ = ncz; landPk.order = 0;
                landPk.data = serializeChunkNative(c);
            }
        }
        p.teleportImmediate(new Location(x, y, z, 0, 0, target));
        // teleportImmediate 立即下发 MOVE_PLAYER mode=1（teleport() 会等 3×3 区块
        // 全部走原生通道发完才发位置，而桥推送的区块不进 usedChunks，客户端永远收不到新坐标）
        p.setDimension(); // 发 ChangeDimensionPacket（读取当前 level 的维度）
        if (landPk != null) {
            inChunkDrain = true;
            try {
                p.batchDataPacket(landPk);
            } finally {
                inChunkDrain = false;
            }
            pendingChunkPkKeys.remove(landKey);
            directSent = true;
            getLogger().info("[BridgeSync] 落点区块 (" + ncx + "," + ncz + ") dim=" + dim + " 切维度后直发");
        }
        localPlayerDims.put(p.getUniqueId(), dim);
        lastPlayerMove.remove(p.getUniqueId().toString());
        // 换维度重新武装开局突发：客户端在新维度没有任何地形，且加载界面里
        // 玩家无法移动——若沿用「呆住暂停补发」，区块会被无限期扣住，地形
        // 永远发不出去，客户端卡死在加载界面（2026-12-27 地狱一直卡加载地形）
        // 落点区块已直发，突发额度相应减 1
        initialBurstRemaining = directSent ? 8 : 9;
        burstStartTick = Server.getInstance().getTick();
        lastMoveTick = Server.getInstance().getTick();
        lastRefX = Double.NaN; lastRefZ = Double.NaN;
        priorityChunkKeys.clear();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 2; dz++) {
                priorityChunkKeys.add(dim + ":" + (ncx + dx) + "," + (ncz + dz));
            }
        }
        requeuePriorityChunks();
        onLocalDimChanged(p, dim);
    }

    private void handleTp(Player p, String[] parts) {
        try {
            if (parts.length >= 4) {
                double x = Double.parseDouble(parts[1]);
                double y = Double.parseDouble(parts[2]);
                double z = Double.parseDouble(parts[3]);
                if (y < 0 || y > 127) { p.sendMessage("§cY 需在 0-127"); return; }
                p.teleportImmediate(new Location(x, y, z, p.getYaw(), p.getPitch(), p.getLevel()));
                p.sendMessage("§a已传送到 " + (int) x + "," + (int) y + "," + (int) z);
            } else if (parts.length == 2) {
                Player t = null;
                for (Player o : Server.getInstance().getOnlinePlayers().values()) {
                    if (o.getName().equalsIgnoreCase(parts[1])) { t = o; break; }
                }
                if (t == null) {
                    // 本端没有这个名字：找 Java 玩家镜像（跨端找人传送）
                    Virtual mv = null;
                    for (Virtual vv : remotePlayers.values()) {
                        if (vv.name.equalsIgnoreCase(parts[1])) { mv = vv; break; }
                    }
                    if (mv == null) { p.sendMessage("§c找不到玩家 " + parts[1]); return; }
                    if (mv.dim == dimOf(p.getLevel())) {
                        p.teleportImmediate(new Location(mv.x, mv.y, mv.z, p.getYaw(), p.getPitch(), p.getLevel()));
                    } else {
                        teleportLocalCrossDim(p, mv.dim, mv.x, mv.y, mv.z);
                    }
                    p.sendMessage("§a已传送到 " + mv.name);
                    getLogger().info("[BridgeSync] " + p.getName() + " 跨端传送到 Java 玩家 " + mv.name
                            + " dim=" + mv.dim);
                    return;
                }
                if (dimOf(t.getLevel()) != dimOf(p.getLevel())) {
                    p.sendMessage("§c目标在其他维度，暂不支持跨维度传送");
                    return;
                }
                p.teleportImmediate(t.getLocation());
                p.sendMessage("§a已传送到 " + t.getName());
            } else {
                p.sendMessage("§c用法: /tp <x> <y> <z> 或 /tp <玩家名>");
            }
        } catch (NumberFormatException nfe) {
            p.sendMessage("§c坐标格式不对");
        }
    }

    private void handleGamemode(Player p, String[] parts) {
        if (parts.length < 2) { p.sendMessage("§c用法: /gamemode <0|1|survival|creative>"); return; }
        String g = parts[1].toLowerCase();
        int mode;
        if (g.equals("0") || g.equals("s") || g.equals("survival")) mode = 0;
        else if (g.equals("1") || g.equals("c") || g.equals("creative")) mode = 1;
        else { p.sendMessage("§c未知模式 " + parts[1]); return; }
        p.setGamemode(mode);
        p.sendMessage("§a已切换到 " + (mode == 1 ? "创造" : "生存") + "模式");
    }

    /** 解析方块名或数字 id（/setblock /fill /give 共用） */
    private static Integer parseBlockOrItemId(String name) {
        Integer id = BLOCK_NAMES.get(name.toLowerCase());
        if (id == null) {
            try { id = Integer.parseInt(name); } catch (NumberFormatException e2) { id = null; }
        }
        return id;
    }

    private void handleFill(Player p, String[] parts) {
        if (parts.length < 8) {
            p.sendMessage("§c用法: /fill <x1> <y1> <z1> <x2> <y2> <z2> <方块名或id> [数据值]");
            p.sendMessage("§7例: /fill 100 70 60 110 70 70 stone");
            return;
        }
        try {
            int x1 = (int) Double.parseDouble(parts[1]), y1 = (int) Double.parseDouble(parts[2]), z1 = (int) Double.parseDouble(parts[3]);
            int x2 = (int) Double.parseDouble(parts[4]), y2 = (int) Double.parseDouble(parts[5]), z2 = (int) Double.parseDouble(parts[6]);
            String name = parts[7].toLowerCase();
            Integer id = parseBlockOrItemId(name);
            if (id == null || id < 0 || id > 255) { p.sendMessage("§c不认识的方块名 " + parts[7]); return; }
            int meta = parts.length >= 9 ? (Integer.parseInt(parts[8]) & 0x0F) : 0;
            int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
            int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
            int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
            long volume = (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
            if (minY < 0 || maxY > 127) { p.sendMessage("§cY 需在 0-127"); return; }
            if (volume > 32768) { p.sendMessage("§c区域太大（" + volume + " 格），一次最多 32768 格"); return; }
            Level lv = p.getLevel();
            int dim = dimOf(lv);
            suppressBlockEvents = true;
            List<UpdateBlockPacket.Entry> records = new ArrayList<>();
            try {
                for (int x = minX; x <= maxX; x++) {
                    for (int y = minY; y <= maxY; y++) {
                        for (int z = minZ; z <= maxZ; z++) {
                            lv.setBlock(new Vector3(x, y, z), Block.get(id, meta), false);
                            unknownBlocks.remove(dim + ":" + x + "," + y + "," + z);
                            records.add(new UpdateBlockPacket.Entry(x, z, y, id, meta, UpdateBlockPacket.FLAG_ALL_PRIORITY));
                            send(SyncMessage.withDim(SyncMessage.blockChange(x, y, z, mapper.bedrockToState(id, meta),
                                    "nukkit:fill"), dim));
                        }
                    }
                }
            } finally {
                suppressBlockEvents = false;
            }
            // 分包广播，单包最多 512 条记录，避免一个巨型包卡客户端
            for (int i = 0; i < records.size(); i += 512) {
                UpdateBlockPacket pk = new UpdateBlockPacket();
                pk.records = records.subList(i, Math.min(i + 512, records.size()))
                        .toArray(new UpdateBlockPacket.Entry[0]);
                broadcast(pk, dim);
            }
            p.sendMessage("§a已填充 " + volume + " 格 " + id + ":" + meta
                    + " @ (" + minX + "," + minY + "," + minZ + ")-(" + maxX + "," + maxY + "," + maxZ + ")");
        } catch (NumberFormatException nfe) {
            p.sendMessage("§c参数格式不对");
        }
    }

    /** /give 常用物品名（方块名走 BLOCK_NAMES） */
    private static final Map<String, Integer> ITEM_NAMES = new HashMap<>();
    static {
        ITEM_NAMES.put("iron_ingot", 265); ITEM_NAMES.put("铁锭", 265);
        ITEM_NAMES.put("gold_ingot", 266); ITEM_NAMES.put("金锭", 266);
        ITEM_NAMES.put("diamond", 264);   ITEM_NAMES.put("钻石", 264);
        ITEM_NAMES.put("string", 287);    ITEM_NAMES.put("线", 287);
        ITEM_NAMES.put("leather", 334);   ITEM_NAMES.put("皮革", 334);
        ITEM_NAMES.put("feather", 288);   ITEM_NAMES.put("羽毛", 288);
        ITEM_NAMES.put("gunpowder", 289);
        ITEM_NAMES.put("stick", 280);     ITEM_NAMES.put("木棍", 280);
        ITEM_NAMES.put("sugar_cane", 338); ITEM_NAMES.put("cane", 338); ITEM_NAMES.put("甘蔗", 338);
        ITEM_NAMES.put("wheat", 296);     ITEM_NAMES.put("小麦", 296);
        ITEM_NAMES.put("seeds", 295);
        ITEM_NAMES.put("apple", 260);     ITEM_NAMES.put("苹果", 260);
        ITEM_NAMES.put("bread", 297);     ITEM_NAMES.put("面包", 297);
        ITEM_NAMES.put("porkchop", 319);  ITEM_NAMES.put("生猪排", 319);
        ITEM_NAMES.put("cooked_porkchop", 320); ITEM_NAMES.put("熟猪排", 320);
        ITEM_NAMES.put("beef", 363);      ITEM_NAMES.put("生牛肉", 363);
        ITEM_NAMES.put("cooked_beef", 364); ITEM_NAMES.put("牛排", 364);
        ITEM_NAMES.put("chicken", 365);   ITEM_NAMES.put("生鸡肉", 365);
        ITEM_NAMES.put("cooked_chicken", 366); ITEM_NAMES.put("熟鸡肉", 366);
        ITEM_NAMES.put("bone", 352);      ITEM_NAMES.put("骨头", 352);
        ITEM_NAMES.put("arrow", 262);     ITEM_NAMES.put("箭", 262);
        ITEM_NAMES.put("bow", 261);       ITEM_NAMES.put("弓", 261);
        ITEM_NAMES.put("diamond_sword", 276);
        ITEM_NAMES.put("iron_sword", 267);
        ITEM_NAMES.put("diamond_pickaxe", 278);
        ITEM_NAMES.put("iron_pickaxe", 270);
        ITEM_NAMES.put("bucket", 325);    ITEM_NAMES.put("铁桶", 325);
        ITEM_NAMES.put("coal", 263);      ITEM_NAMES.put("煤炭", 263);
        ITEM_NAMES.put("flint", 318);     ITEM_NAMES.put("燧石", 318);
        ITEM_NAMES.put("ender_pearl", 368); ITEM_NAMES.put("末影珍珠", 368);
    }

    private void handleGive(Player p, String[] parts) {
        // /give <物品名或id> [数量] 或 /give <玩家名> <物品名或id> [数量]
        if (parts.length < 2) {
            p.sendMessage("§c用法: /give <物品名或id> [数量] 或 /give <玩家名> <物品名或id> [数量]");
            p.sendMessage("§7例: /give iron_ingot 64  /give YUMAN diamond 10");
            return;
        }
        Player target = null;
        String itemArg;
        int count = 1;
        // 第一个参数是在线玩家名 → 指定目标
        for (Player o : Server.getInstance().getOnlinePlayers().values()) {
            if (o.getName().equalsIgnoreCase(parts[1])) { target = o; break; }
        }
        if (target != null) {
            if (parts.length < 3) { p.sendMessage("§c用法: /give <玩家名> <物品名或id> [数量]"); return; }
            itemArg = parts[2];
            if (parts.length >= 4) {
                try { count = Integer.parseInt(parts[3]); } catch (NumberFormatException nfe) { count = -1; }
            }
        } else {
            target = p;
            itemArg = parts[1];
            if (parts.length >= 3) {
                try { count = Integer.parseInt(parts[2]); } catch (NumberFormatException nfe) { count = -1; }
            }
        }
        if (count < 1 || count > 2304) { p.sendMessage("§c数量需在 1-2304"); return; }
        Integer id = parseBlockOrItemId(itemArg);
        if (id == null) id = ITEM_NAMES.get(itemArg.toLowerCase());
        if (id == null || id < 0) { p.sendMessage("§c不认识的物品名 " + itemArg); return; }
        Item item = Item.get(id, 0, count);
        target.getInventory().addItem(item);
        target.sendMessage("§a获得了 " + itemArg + " x" + count);
        if (target != p) p.sendMessage("§a已给 " + target.getName() + " " + itemArg + " x" + count);
    }

    private void handleBan(Player p, String[] parts) {
        if (parts.length < 2) {
            p.sendMessage("§c用法: /ban <玩家名>");
            p.sendMessage("§7用 /ban 玩家名 封禁，封禁后该玩家无法进服");
            return;
        }
        String name = parts[1];
        Server server = Server.getInstance();
        if (server.getNameBans().isBanned(name.toLowerCase())) {
            p.sendMessage("§c" + name + " 已被封禁");
            return;
        }
        server.getNameBans().addBan(name.toLowerCase(), "被管理员封禁", null, "BridgeSync");
        // 在线则立即踢出
        for (Player o : server.getOnlinePlayers().values()) {
            if (o.getName().equalsIgnoreCase(name)) {
                o.kick("§c你已被封禁");
                break;
            }
        }
        getLogger().warning(p.getName() + " 封禁了玩家 " + name);
        p.sendMessage("§a已封禁 " + name);
    }

    private void handleSetblock(Player p, String[] parts) {
        if (parts.length < 5) {
            p.sendMessage("§c用法: /setblock <x> <y> <z> <方块名或id> [数据值]");
            p.sendMessage("§7常用: stone grass dirt cobblestone planks sand glass log wool obsidian torch chest ...");
            return;
        }
        try {
            int x = (int) Double.parseDouble(parts[1]);
            int y = (int) Double.parseDouble(parts[2]);
            int z = (int) Double.parseDouble(parts[3]);
            if (y < 0 || y > 127) { p.sendMessage("§cY 需在 0-127"); return; }
            String name = parts[4].toLowerCase();
            Integer id = BLOCK_NAMES.get(name);
            if (id == null) {
                try { id = Integer.parseInt(name); } catch (NumberFormatException e2) { id = null; }
            }
            if (id == null || id < 0 || id > 255) { p.sendMessage("§c不认识的方块名 " + parts[4]); return; }
            int meta = parts.length >= 6 ? (Integer.parseInt(parts[5]) & 0x0F) : 0;
            Level lv = p.getLevel();
            int dim = dimOf(lv);
            unknownBlocks.remove(dim + ":" + x + "," + y + "," + z);
            suppressBlockEvents = true;
            try {
                lv.setBlock(new Vector3(x, y, z), Block.get(id, meta), false);
            } finally {
                suppressBlockEvents = false;
            }
            UpdateBlockPacket pk = new UpdateBlockPacket();
            pk.records = new UpdateBlockPacket.Entry[]{
                    new UpdateBlockPacket.Entry(x, z, y, id, meta, UpdateBlockPacket.FLAG_ALL_PRIORITY)
            };
            broadcast(pk, dim);
            // 同步到 Java 权威端，防止被权威地形覆盖
            send(SyncMessage.withDim(SyncMessage.blockChange(x, y, z, mapper.bedrockToState(id, meta),
                    "nukkit:setblock"), dim));
            p.sendMessage("§a已放置 " + id + ":" + meta + " @ " + x + "," + y + "," + z);
        } catch (NumberFormatException nfe) {
            p.sendMessage("§c参数格式不对");
        }
    }

    // ====================== 鞘翅（改名胸甲可飞）======================

    /** 玩家是否穿着名为「鞘翅」的胸甲（0.14 无鞘翅，用改名盔甲代替） */
    private boolean hasElytraChest(Player p) {
        try {
            for (int slot = 36; slot <= 39; slot++) {
                Item it = p.getInventory().getItem(slot);
                if (it != null && isElytraItem(it)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean isElytraItem(Item it) {
        int id = it.getId();
        // 皮革/锁链/铁/钻/金胸甲
        if (id != 299 && id != 303 && id != 307 && id != 311 && id != 315) return false;
        return it.hasCustomName() && it.getCustomName().contains("鞘翅");
    }

    /** 穿鞘翅 → 允许飞行；脱下 → 生存模式收回飞行 */
    private void tickElytra() {
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            boolean has = hasElytraChest(p);
            if (has && !p.getAllowFlight()) {
                p.setAllowFlight(true);
                p.sendMessage("§b鞘翅已装备，双击跳跃起飞");
            } else if (!has && p.getAllowFlight() && p.getGamemode() == 0) {
                p.setAllowFlight(false);
            }
        }
    }

    // ====================== 动物数量管控（每种最多5只，慢速补充）======================

    private static final int ANIMAL_CAP = 2;   // 同种生物上限：猪/羊/牛/鸡各 2 只（2026-12-27 生物过多卡死，5→2）
    private static final long HERD_SPAWN_INTERVAL_TICKS = 1200L;  // 猪/羊/牛每60秒随机补1只（2026-12-27 按用户要求）
    private static final long CHICKEN_SPAWN_INTERVAL_TICKS = 1800L; // 鸡每90秒1只（2026-12-27 按用户要求）
    private final java.util.Map<String, Long> lastSpawnByType = new HashMap<>();
    /** 动物补充计时：只在有玩家在线时累加（玩家不在线时暂停） */
    private long onlineAnimalTicks = 0;

    /**
     * 主世界动物数量管控：
     * 1) 同种生物超过 5 只时，删掉离玩家最远的（进服瞬间区块自带的一大批 0.25 秒内清掉）；
     * 2) 低于上限时慢速补充：开局从猪/羊/牛/鸡里随机选一种立即刷 1 只，
     *    之后猪/羊/牛轮流每 90 秒补 1 只，鸡每 60 秒补 1 只，在随机玩家 6~14 格外的地表生成；
     * 3) 玩家周围 3×3 区块之外的原生动物由实体扫描直接删除（玩家走开即清）。
     * 只管 Nukkit 原生动物；Java 同步的镜像动物由 Java 端密度管控负责。
     */
    private void tickAnimalControl() {
        Level lv = levelOf(0);
        if (lv == null) return;
        Map<String, List<Entity>> byType = new HashMap<>();
        for (Entity e : lv.getEntities()) {
            if (e.closed || (e instanceof Player)) continue;
            if (realKeys.containsKey(e.getId())) continue;
            String t = null;
            if (e instanceof EntityPig) t = "Pig";
            else if (e instanceof EntitySheep) t = "Sheep";
            else if (e instanceof EntityCow) t = "Cow";
            else if (e instanceof EntityChicken) t = "Chicken";
            if (t != null) byType.computeIfAbsent(t, k -> new ArrayList<>()).add(e);
        }
        for (String type : new String[]{"Pig", "Sheep", "Cow", "Chicken"}) {
            cullToCap(lv, byType.getOrDefault(type, new ArrayList<>()), ANIMAL_CAP, type);
        }
        if (Server.getInstance().getOnlinePlayers().isEmpty()) return;
        // 补充计时只在有玩家在线时走：玩家不在线，倒计时暂停，
        // 进服后随机首刷 1 只，之后按间隔慢慢补
        onlineAnimalTicks++;
        long now = onlineAnimalTicks;
        // 卡方块检查只在生成那一刻做（spawnAnimalSlow 里的脚+头实心检查），
        // 不做周期性全量扫描，保留性能

        // 开局：从猪/羊/牛/鸡里随机选一种立即刷 1 只（每次进服随机一种）
        if (lastSpawnByType.isEmpty()) {
            java.util.concurrent.ThreadLocalRandom rnd = java.util.concurrent.ThreadLocalRandom.current();
            String[] kinds = {"Pig", "Sheep", "Cow", "Chicken"};
            String type = kinds[rnd.nextInt(kinds.length)];
            if (byType.getOrDefault(type, new ArrayList<>()).size() < ANIMAL_CAP
                    && spawnAnimalSlow(lv, type)) {
                lastSpawnByType.put(type, now);
                getLogger().info("[BridgeSync] 开局随机首刷 " + type + " 1 只");
            }
            return;
        }
        // 猪/羊/牛：每 60 秒随机选一种补 1 只（各类型不超上限）。
        // 首次见到该类型只记时间不刷：否则开局首刷一种后，
        // 其他类型会因"无记录"被当成该立即补，跟着冒出来
        List<String> herdEligible = new ArrayList<>();
        for (String type : new String[]{"Pig", "Sheep", "Cow"}) {
            List<Entity> list = byType.getOrDefault(type, new ArrayList<>());
            if (list.size() >= ANIMAL_CAP) continue;
            Long last = lastSpawnByType.get(type);
            if (last == null) {
                lastSpawnByType.put(type, now);
                continue;
            }
            if (now - last >= HERD_SPAWN_INTERVAL_TICKS) herdEligible.add(type);
        }
        if (!herdEligible.isEmpty()) {
            String type = herdEligible.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(herdEligible.size()));
            List<Entity> list = byType.getOrDefault(type, new ArrayList<>());
            if (spawnAnimalSlow(lv, type)) {
                lastSpawnByType.put(type, now);
                getLogger().info("[BridgeSync] 慢速补 " + type + " 1 只（当前 " + (list.size() + 1) + "/" + ANIMAL_CAP + "）");
            }
        }
        // 鸡：每 90 秒补 1 只（首次只记时间，不立即刷）
        List<Entity> chickens = byType.getOrDefault("Chicken", new ArrayList<>());
        if (chickens.size() < ANIMAL_CAP) {
            Long last = lastSpawnByType.get("Chicken");
            if (last == null) {
                lastSpawnByType.put("Chicken", now);
            } else if (now - last >= CHICKEN_SPAWN_INTERVAL_TICKS) {
                if (spawnAnimalSlow(lv, "Chicken")) {
                    lastSpawnByType.put("Chicken", now);
                    getLogger().info("[BridgeSync] 慢速补鸡 1 只（当前 " + (chickens.size() + 1) + "/" + ANIMAL_CAP + "）");
                }
            }
        }
    }

    /** 超上限时删离玩家最远的 */
    private void cullToCap(Level lv, List<Entity> list, int cap, String label) {
        if (list.size() <= cap) return;
        final Level flv = lv;
        list.sort((a, b) -> Double.compare(
                nearestPlayerDist2(flv, b.getX(), b.getZ()),
                nearestPlayerDist2(flv, a.getX(), a.getZ())));
        int excess = list.size() - cap;
        for (int i = 0; i < excess; i++) {
            Entity e = list.get(i);
            broadcastRemoveEntity(e);
            try { e.close(); } catch (Exception ignored) {}
            lastEntityMove.remove(e.getId());
            // 同步通知 Java 删掉对应镜像（无掉落），避免镜像留在 Java 世界窒息掉落
            send(SyncMessage.entityDespawn("nukkit:" + e.getId()));
        }
        getLogger().info("[BridgeSync] " + label + "数量超限，已清理 " + excess + " 只（上限 " + cap + "）");
    }

    /**
     * 服务端删除实体前必须向客户端广播 RemoveEntityPacket：
     * Entity.close() 只摘除服务端实体，客户端不知道，贴图会永远留在原地——
     * 表现为"实体（碰撞箱）没了、贴图还在、怎么都打不到"。
     */
    private void broadcastRemoveEntity(Entity e) {
        RemoveEntityPacket pk = new RemoveEntityPacket();
        pk.eid = e.getId();
        broadcast(pk, -1);
    }

    private static double nearestPlayerDist2(Level lv, double x, double z) {
        double best = Double.MAX_VALUE;
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            if (p.getLevel() != lv) continue;
            double dx = p.getX() - x, dz = p.getZ() - z;
            double d = dx * dx + dz * dz;
            if (d < best) best = d;
        }
        return best;
    }

    /** 实体脚底是否卡在实体方块里（会窒息） */
    private boolean insideSolid(Level lv, Entity e) {
        return isSolidAt(lv, e.getFloorX(), e.getFloorY(), e.getFloorZ());
    }

    /** 指定坐标是否为实体方块；查不到时按实心处理（生成场景宁可不刷） */
    private boolean isSolidAt(Level lv, int x, int y, int z) {
        try {
            Block b = lv.getBlock(new Vector3(x, y, z));
            return b != null && b.isSolid();
        } catch (Exception ex) {
            return true;
        }
    }

    /** 在随机玩家 6~14 格外的地表生成 1 只动物；区块未加载或位置不合适则跳过本轮 */
    private boolean spawnAnimalSlow(Level lv, String type) {
        List<Player> players = new ArrayList<>();
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            if (p.getLevel() == lv) players.add(p);
        }
        // 玩家在地下（挖矿）或高空（飞行）时不补充：地表刷出的动物与玩家体感无关，
        // 还可能在玩家看不见的地方堆积
        List<Player> surface = new ArrayList<>();
        for (Player p : players) {
            int sy = lv.getHighestBlockAt(p.getFloorX(), p.getFloorZ());
            double dev = p.getY() - sy;
            if (dev >= -8 && dev <= 20) surface.add(p);
        }
        if (surface.isEmpty()) return false;
        java.util.concurrent.ThreadLocalRandom r = java.util.concurrent.ThreadLocalRandom.current();
        Player p = surface.get(r.nextInt(surface.size()));
        for (int attempt = 0; attempt < 8; attempt++) {
            double ang = r.nextDouble() * Math.PI * 2;
            double dist = 6 + r.nextDouble() * 8;
            int x = p.getFloorX() + (int) (Math.cos(ang) * dist);
            int z = p.getFloorZ() + (int) (Math.sin(ang) * dist);
            BaseFullChunk chunk = lv.getChunk(x >> 4, z >> 4, false);
            if (chunk == null) continue;
            int topY = lv.getHighestBlockAt(x, z);
            // 水面不刷（扫到实心会把动物按进水底）
            Block topB = lv.getBlock(new Vector3(x, topY, z));
            if (topB != null && (topB.getId() == 8 || topB.getId() == 9
                    || topB.getId() == 10 || topB.getId() == 11)) continue;
            // 跳过草丛/花等非实心装饰，落到真实实心地面上
            int y = topY + 1;
            while (y > 2 && !isSolidAt(lv, x, y - 1, z)) y--;
            if (y <= 1 || y > 126) continue;
            // 脚+头两格都必须是非实体方块，避免刷进方块里窒息
            if (isSolidAt(lv, x, y, z) || isSolidAt(lv, x, y + 1, z)) continue;
            try {
                CompoundTag nbt = new CompoundTag()
                        .putList(new ListTag<DoubleTag>("Pos")
                                .add(new DoubleTag("", x + 0.5)).add(new DoubleTag("", y)).add(new DoubleTag("", z + 0.5)))
                        .putList(new ListTag<DoubleTag>("Motion")
                                .add(new DoubleTag("", 0)).add(new DoubleTag("", 0)).add(new DoubleTag("", 0)))
                        .putList(new ListTag<FloatTag>("Rotation")
                                .add(new FloatTag("", 0)).add(new FloatTag("", 0)));
                Entity ent = Entity.createEntity(type, chunk, nbt);
                if (ent == null) {
                    // 生成失败记下来（尤其羊），连续失败说明该类型有问题
                    getLogger().warning("[BridgeSync] 生成 " + type + " 失败（createEntity 返回空）");
                    return false;
                }
                ent.spawnToAll();
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }

    // ====================== 镜像生物范围清理（蜘蛛等贴图镜像走这里）======================

    /** 该维度生物总数上限（真实+贴图镜像），防止进服瞬间存量生物涌上来刷屏 */
    private static final int MOB_TOTAL_CAP = 8;

    /** 统计某维度生物总数：真实镜像实体 + 贴图镜像 */
    private int countMobsInDim(int dim) {
        int n = 0;
        for (Entity e : realEntities.values()) {
            if (!e.closed && dimOf(e.getLevel()) == dim) n++;
        }
        for (Virtual v : remoteEntities.values()) {
            if (v.dim == dim) n++;
        }
        return n;
    }

    /** 玩家周围 ±1 区块（3×3，约 16 格）内是否有同维度玩家 */
    private boolean nearAnyPlayer3x3(double x, double z, int dim) {
        int pcx = ((int) x) >> 4, pcz = ((int) z) >> 4;
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            if (dimOf(p.getLevel()) != dim) continue;
            int dx = (((int) p.getX()) >> 4) - pcx, dz = (((int) p.getZ()) >> 4) - pcz;
            if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) return true;
        }
        return false;
    }

    /**
     * 贴图镜像生物范围清理：玩家周围 ±1 区块（3×3）之外的镜像（蜘蛛等无法实体化的类型）
     * 直接从客户端移除。此前镜像只增不删，玩家走开后蜘蛛还挂在原地。
     * 玩家回到附近后，Java 端生物一移动就会重新同步出现。
     */
    private void tickMirrorCleanup() {
        if (remoteEntities.isEmpty()) return;
        List<String> gone = new ArrayList<>();
        for (Map.Entry<String, Virtual> en : remoteEntities.entrySet()) {
            Virtual v = en.getValue();
            if (!nearAnyPlayer3x3(v.x, v.z, v.dim)) gone.add(en.getKey());
        }
        for (String key : gone) {
            Virtual v = remoteEntities.remove(key);
            if (v == null) continue;
            RemoveEntityPacket pk = new RemoveEntityPacket();
            pk.eid = v.eid;
            broadcast(pk, v.dim);
        }
        if (!gone.isEmpty()) {
            getLogger().info("[BridgeSync] 范围外镜像生物清理 " + gone.size() + " 只");
        }
    }

    // ====================== 地面合成（0.14 合成新版本物品）======================

    private static final class CraftRecipe {
        final String name;
        final Item[] inputs;
        final Item output;
        CraftRecipe(String name, Item[] inputs, Item output) {
            this.name = name;
            this.inputs = inputs;
            this.output = output;
        }
    }

    /** 把材料丢在脚边即可合成；材料用 (id,数据值,名字) 精确匹配 */
    private static final List<CraftRecipe> RECIPES = new ArrayList<>();
    static {
        // 鞘翅：线x2 + 皮革x2
        RECIPES.add(new CraftRecipe("§b鞘翅",
                new Item[]{Item.get(Item.STRING, 0, 2), Item.get(Item.LEATHER, 0, 2)},
                Item.get(307).setCustomName("§b鞘翅")));
        // 竹子：甘蔗x2
        RECIPES.add(new CraftRecipe("§a竹子",
                new Item[]{Item.get(338, 0, 2)},
                Item.get(338).setCustomName("§a竹子")));
        // 木桶：木板x4
        RECIPES.add(new CraftRecipe("§6木桶",
                new Item[]{Item.get(5, 0, 4)},
                Item.get(1).setCustomName("§6木桶")));
        // 灯笼：火把x1 + 铁锭x4
        RECIPES.add(new CraftRecipe("§e灯笼",
                new Item[]{Item.get(50, 0, 1), Item.get(Item.IRON_INGOT, 0, 4)},
                Item.get(50).setCustomName("§e灯笼")));
        // 钟：金锭x4 + 木板x1
        RECIPES.add(new CraftRecipe("§e钟",
                new Item[]{Item.get(Item.GOLD_INGOT, 0, 4), Item.get(5, 0, 1)},
                Item.get(41).setCustomName("§e钟")));
    }

    /** /craft <配方名或序号>：按序号或去色名匹配配方 */
    private static CraftRecipe findRecipe(String arg) {
        try {
            int idx = Integer.parseInt(arg.trim());
            if (idx >= 1 && idx <= RECIPES.size()) return RECIPES.get(idx - 1);
            return null;
        } catch (NumberFormatException ignored) { }
        String a = arg.trim();
        for (CraftRecipe r : RECIPES) {
            if (r.name.equals(a) || r.name.replaceAll("§.", "").equals(a)) return r;
        }
        return null;
    }

    private static String itemKey(Item i) {
        return i.getId() + ":" + i.getDamage() + ":" + (i.hasCustomName() ? i.getCustomName() : "");
    }

    /** /crafts 展示用物品中文名 */
    private static String itemNameCn(int id) {
        switch (id) {
            case 287: return "线";
            case 334: return "皮革";
            case 338: return "甘蔗";
            case 5: return "木板";
            case 50: return "火把";
            case 265: return "铁锭";
            case 266: return "金锭";
            case 1: return "石头";
            case 41: return "金块";
            default: return "物品" + id;
        }
    }

    /** 扫描玩家脚边掉落物，凑齐配方就合成 */
    private void tickCrafting() {
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            Level lv = p.getLevel();
            Map<String, List<EntityItem>> near = new HashMap<>();
            try {
                for (Entity ent : lv.getEntities()) {
                    if (!(ent instanceof EntityItem) || ent.closed) continue;
                    if (ent.distanceSquared(p) > 6.25) continue; // 2.5 格内
                    near.computeIfAbsent(itemKey(((EntityItem) ent).getItem()), k -> new ArrayList<>())
                            .add((EntityItem) ent);
                }
            } catch (Exception ignored) { continue; }
            if (near.isEmpty()) continue;
            for (CraftRecipe r : RECIPES) {
                if (!recipeMatched(r, near)) continue;
                consumeInputs(r, near);
                p.getInventory().addItem(r.output.clone());
                p.sendMessage("§a合成成功: " + r.name);
            }
        }
    }

    private boolean recipeMatched(CraftRecipe r, Map<String, List<EntityItem>> near) {
        for (Item need : r.inputs) {
            List<EntityItem> list = near.get(itemKey(need));
            if (list == null) return false;
            int total = 0;
            for (EntityItem ei : list) total += ei.getItem().getCount();
            if (total < need.getCount()) return false;
        }
        return true;
    }

    private void consumeInputs(CraftRecipe r, Map<String, List<EntityItem>> near) {
        for (Item need : r.inputs) {
            int left = need.getCount();
            for (EntityItem ei : near.get(itemKey(need))) {
                if (left <= 0) break;
                Item it = ei.getItem();
                int take = Math.min(left, it.getCount());
                left -= take;
                int remain = it.getCount() - take;
                ei.kill();
                if (remain > 0) {
                    Item rest = it.clone();
                    rest.setCount(remain);
                    ei.getLevel().dropItem(ei.getLocation(), rest);
                }
            }
        }
    }

    @EventHandler
    public void onBlockBreak(BlockBreakEvent e) {
        Block b = e.getBlock();
        // 新版本方块：0.14 无原生掉落，改掉命名石头（旧版贴图 + 新版名字）
        String key = blockKey(b);
        String name = unknownBlocks.remove(key);
        if (name != null) {
            e.setDrops(new Item[0]);
            Item drop = Item.get(Item.STONE, 0, 1);
            drop.setCustomName(name);
            b.getLevel().dropItem(b.add(0.5, 0.5, 0.5), drop);
        }
        broadcastBlock(b, "break");
    }

    @EventHandler
    public void onBlockPlace(BlockPlaceEvent e) {
        Block b = e.getBlock();
        unknownBlocks.remove(blockKey(b));
        broadcastBlock(b, "place");
    }

    private String blockKey(Block b) {
        int dim = b.getLevel() != null ? dimOf(b.getLevel()) : 0;
        return dim + ":" + (int) b.getX() + "," + (int) b.getY() + "," + (int) b.getZ();
    }

    private void broadcastBlock(Block b, String action) {
        if (suppressBlockEvents || b == null) return;
        int x = (int) b.getX(), y = (int) b.getY(), z = (int) b.getZ();
        // 挖掉方块：事件里的 b 是被挖前的方块，发它的状态会让对端把方块复原。
        // 必须发空气（state=0）。
        int state = "break".equals(action) ? 0 : mapper.bedrockToState(b.getId(), b.getDamage());
        int dim = b.getLevel() != null ? dimOf(b.getLevel()) : 0;
        // 统一向对端广播权威方块变化；若本端非权威，对端会回传权威结果
        send(SyncMessage.withDim(SyncMessage.blockChange(x, y, z, state, "nukkit:" + action), dim));
    }

    // 注意：Nukkit 0.14.3 的事件派发会把父类 EntityDamageEvent 也传给子类参数的
    // 处理方法（argument type mismatch），因此两个伤害事件必须合并为一个方法处理。
    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        Entity victim = e.getEntity();
        boolean byEntity = e instanceof EntityDamageByEntityEvent;
        // 穿鞘翅的玩家免疫摔落伤害（0.14 飞行落地会摔死，原版鞘翅也免疫）
        if (victim instanceof Player && e.getCause() == EntityDamageEvent.CAUSE_FALL
                && hasElytraChest((Player) victim)) {
            e.setCancelled(true);
            return;
        }
        // 玩家的环境伤害（摔落/溺水等）不同步，与原有行为一致
        if (victim instanceof Player && !byEntity) return;
        // 真实镜像生物免疫本地环境伤害（窒息/摔落/溺水等，虚空除外）：
        // 血量以 Java 端为准，防止"卡方块→闷死→掉肉→Java 原体还在→再实体化"死循环。
        // 落点防埋只在实体化那一刻做（spawnReal 里的 unburyY），
        // 之后一律不管：不挪位置、不干预，只保证不被环境伤害弄死掉肉。
        if (!byEntity && realKeys.containsKey(victim.getId())
                && e.getCause() != EntityDamageEvent.CAUSE_VOID) {
            e.setCancelled(true);
            return;
        }
        // 原生动物同样免疫本地环境伤害（虚空除外）：地形重同步覆盖/落坑导致的
        // 环境死亡会在玩家耳边反复播放死亡音效（2026-12-27 用户报告鸡/猪死亡声），
        // 且数量本就由管控逻辑限量，环境死亡只会造成无谓的音效骚扰。
        // 玩家攻击（byEntity）不受影响，仍可正常猎杀。
        if (!byEntity && (victim instanceof EntityPig || victim instanceof EntitySheep
                || victim instanceof EntityCow || victim instanceof EntityChicken)
                && !realKeys.containsKey(victim.getId())
                && e.getCause() != EntityDamageEvent.CAUSE_VOID) {
            e.setCancelled(true);
            return;
        }
        // 原生动物受击逃跑：优先背向攻击者逃约 4 格（真实镜像生物由 Java 端原版 AI 反应）。
        // 速度放慢到 0.4/步：太快客户端贴图跟不上，表现为"碰撞箱和贴图分家、打不到"
        if (byEntity && (victim instanceof EntityPig || victim instanceof EntitySheep
                || victim instanceof EntityCow || victim instanceof EntityChicken)
                && !realKeys.containsKey(victim.getId())) {
            java.util.concurrent.ThreadLocalRandom r = java.util.concurrent.ThreadLocalRandom.current();
            double ang;
            Entity damager = ((EntityDamageByEntityEvent) e).getDamager();
            if (damager != null) {
                // 背向攻击者 ±60° 的扇形方向逃
                double away = Math.atan2(victim.getZ() - damager.getZ(), victim.getX() - damager.getX());
                ang = away + (r.nextDouble() - 0.5) * Math.PI * 2.0 / 3.0;
            } else {
                ang = r.nextDouble() * Math.PI * 2;
            }
            MobAI fai = new MobAI();
            fai.targetX = victim.getX() + Math.cos(ang) * 4;
            fai.targetZ = victim.getZ() + Math.sin(ang) * 4;
            fai.speed = 0.4;
            fai.expireTick = Server.getInstance().getTick() + 100;
            fai.active = true;
            mobAI.put(victim.getId(), fai);
        }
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
     * 末影人死亡额外掉落末地门框架（id 120），用于玩家搭建原版形状的末地传送门。
     */
    @EventHandler
    public void onEntityDeath(EntityDeathEvent e) {
        Entity ent = e.getEntity();
        // 原生动物死亡记录死因：环境免疫上线后仍死亡说明有未知死因（2026-12-27 死亡音效排查）
        if (!realKeys.containsKey(ent.getId())
                && (ent instanceof EntityPig || ent instanceof EntitySheep
                || ent instanceof EntityCow || ent instanceof EntityChicken)) {
            EntityDamageEvent cause = ent.getLastDamageCause();
            getLogger().info("[BridgeSync] 原生动物死亡 " + ent.getName()
                    + " @ " + ent.getFloorX() + "," + ent.getFloorY() + "," + ent.getFloorZ()
                    + " 死因=" + (cause == null ? "未知" : causeName(cause.getCause())));
        }
        // 镜像生物死亡保险：除非基岩玩家亲手击杀，否则清空掉落。
        // 镜像的血量以 Java 端为准，非玩家击杀（窒息兜底/同步扣血/指令等）
        // 在本端掉肉会造成"满地捡不起来的猪肉"，Java 端同样清了非玩家掉落。
        if (realKeys.containsKey(ent.getId())) {
            boolean byLocalPlayer = false;
            if (ent.getLastDamageCause() instanceof EntityDamageByEntityEvent) {
                byLocalPlayer = ((EntityDamageByEntityEvent) ent.getLastDamageCause()).getDamager() instanceof Player;
            }
            if (!byLocalPlayer) e.setDrops(new Item[0]);
            // 死亡同样进冷却：死亡路径原本不设冷却，导致"死亡→下一条同步立即重生"
            // 每秒循环（2026-12-27 反复刷出即消失掉肉）。10 秒内该 key 只走贴图镜像。
            String deadKey = realKeys.get(ent.getId());
            if (deadKey != null) {
                realRespawnCooldown.put(deadKey, (long) Server.getInstance().getTick());
                EntityDamageEvent cause = ent.getLastDamageCause();
                getLogger().warning("镜像生物死亡 " + ent.getName() + " [" + deadKey + "] 伤害来源: "
                        + (cause == null ? "未知" : causeName(cause.getCause())
                        + (cause instanceof EntityDamageByEntityEvent
                        ? " by " + ((EntityDamageByEntityEvent) cause).getDamager().getClass().getSimpleName() : "")));
            }
        }
        if (ent instanceof BridgeEnderman) {
            // 只在玩家亲手击杀时掉框架；对端同步来的 setHealth(0) 死亡不重复掉
            boolean byPlayer = false;
            if (ent.getLastDamageCause() instanceof EntityDamageByEntityEvent) {
                byPlayer = ((EntityDamageByEntityEvent) ent.getLastDamageCause()).getDamager() instanceof Player;
            }
            if (byPlayer) {
                java.util.List<Item> drops = new java.util.ArrayList<>(java.util.Arrays.asList(e.getDrops()));
                drops.add(Item.get(120, 0, 1)); // end_portal_frame
                e.setDrops(drops.toArray(new Item[0]));
            }
        }
        String key = realKeys.remove(ent.getId());
        if (key != null) {
            realEntities.remove(key);
            lastEntityMove.remove(ent.getId());
            // 通知 Java 端删掉原体：否则原体还活着会继续同步过来，
            // 表现为"打死的猪又复活了/打猪没反应"
            send(SyncMessage.entityDespawn(key));
        } else if (ent instanceof EntityPig || ent instanceof EntitySheep
                || ent instanceof EntityCow || ent instanceof EntityChicken) {
            // 原生动物死亡：Java 端的镜像还活着，必须同步删掉，
            // 否则 Java 世界留一头打不死的幽灵猪
            mobAI.remove(ent.getId());
            nextWanderAt.remove(ent.getId());
            send(SyncMessage.entityDespawn("nukkit:" + ent.getId()));
        }
    }

    /**
     * 关闭所有世界的原生区块缓存（Level.cacheChunks=false）。
     * 原生 BATCH 缓存包在 DataPacketSendEvent 之外无法逐包识别（BATCH 内层
     * FullChunkDataPacket 不再触发事件），从源头关掉缓存才能保证拦截完整。
     * 世界在插件 onEnable 之后才加载，因此放到 tick 里懒执行。
     */
    private void disableChunkCache() {
        if (cacheDisabled) return;
        try {
            java.lang.reflect.Field f = Level.class.getDeclaredField("cacheChunks");
            f.setAccessible(true);
            for (Level lv : getServer().getLevels().values()) {
                f.setBoolean(lv, false);
                // 已加载世界也压到 4（防止世界先于属性设置加载时仍用默认 10）
                try {
                    java.lang.reflect.Field vf = Level.class.getDeclaredField("viewDistance");
                    vf.setAccessible(true);
                    if (vf.getInt(lv) > 4) vf.setInt(lv, 4);
                } catch (Exception ignored) {}
            }
            cacheDisabled = true;
            getLogger().info("[BridgeSync] 已关闭原生区块缓存（cacheChunks=false，共 "
                    + getServer().getLevels().size() + " 个世界）");
        } catch (Exception e) {
            getLogger().warning("[BridgeSync] 关闭原生区块缓存失败: " + e.getMessage());
        }
    }

    /** 从普通队列里挑距玩家最近的区块（优先加载附近；无玩家时保持先进先出） */
    private Object[] pollNearestChunk() {
        if (pendingChunkPk.isEmpty()) return null;
        Player ref = null;
        for (Player p : Server.getInstance().getOnlinePlayers().values()) { ref = p; break; }
        if (ref == null) return pendingChunkPk.poll();
        int refDim = dimOf(ref.getLevel());
        double px = ref.getX(), pz = ref.getZ();
        Object[] best = null;
        double bestD = Double.MAX_VALUE;
        java.util.Iterator<Object[]> it = pendingChunkPk.iterator();
        while (it.hasNext()) {
            Object[] item = it.next();
            int dim = (Integer) item[0];
            FullChunkDataPacket pk = (FullChunkDataPacket) item[1];
            double d;
            if (dim == refDim) {
                double dx = (pk.chunkX << 4) + 8 - px;
                double dz = (pk.chunkZ << 4) + 8 - pz;
                d = dx * dx + dz * dz;
            } else {
                d = Double.MAX_VALUE / 2; // 其他维度排最后
            }
            if (d < bestD) { bestD = d; best = item; }
        }
        if (best != null) pendingChunkPk.remove(best);
        return best;
    }

    /** 每 0.25 秒扫描本地玩家与生物位置，节流广播 */
    private void tick() {
        disableChunkCache();
        tickElytra();
        tickCrafting();
        tickAnimalControl();
        tickMobAI(Server.getInstance().getTick());
        tickMirrorCleanup();
        tickDeferredSpawns();
        tickVoidGuard();
        // MOTD 在线人数：Nukkit 0.14.3 的 QueryRegenerateEvent 只在启动时统计一次，
        // 且 MOTD 字符串也只在启动时拼一次，之后列表页永远显示 0。
        // 每秒刷新：本端真实玩家 + Java 端镜像玩家（JavaBot 也算真人），再重推一次 MOTD 字符串。
        int queryTick = Server.getInstance().getTick();
        if (queryTick - lastQueryCountTick >= 20) {
            lastQueryCountTick = queryTick;
            try {
                QueryRegenerateEvent q = Server.getInstance().getQueryInformation();
                if (q != null) {
                    q.setPlayerCount(Server.getInstance().getOnlinePlayers().size() + remotePlayers.size());
                    Server.getInstance().getNetwork().setName(Server.getInstance().getMotd());
                }
            } catch (Throwable ignored) {
            }
        }
        // 限速发送区块包：开局前 9 个（3x3）按每 tick 2 个快速发完；
        // 之后每秒最多 3 个（tick 每 5 tick 跑一次，按秒窗口计数），避免进服瞬间
        // 几十个区块包挤在同一帧，客户端主线程解析不过来直接卡死
        int nowTick = Server.getInstance().getTick();
        // 玩家移动检测：呆住不动时暂停区块补发（省流量，一动就恢复）
        Player moveRef = null;
        for (Player p : Server.getInstance().getOnlinePlayers().values()) { moveRef = p; break; }
        if (moveRef == null) {
            lastMoveTick = nowTick; // 无玩家时不暂停
        } else {
            double mx = moveRef.getX(), mz = moveRef.getZ();
            if (Double.isNaN(lastRefX) || Math.abs(mx - lastRefX) + Math.abs(mz - lastRefZ) > 0.05) {
                lastRefX = mx; lastRefZ = mz;
                lastMoveTick = nowTick;
            }
        }
        int sendBudget;
        if (initialBurstRemaining > 0) {
            // 突发期只发 4x4 优先区块；超过 10 秒还没到就放弃突发，转入限速
            if (priorityChunkPk.isEmpty()) {
                if (nowTick - burstStartTick > 200) {
                    initialBurstRemaining = 0;
                    sendBudget = 0;
                } else {
                    sendBudget = 0;
                }
            } else {
                sendBudget = 2;
            }
        } else if (nowTick - lastChunkSendTick >= 5
                && (!priorityChunkPk.isEmpty() || !pendingChunkPk.isEmpty())
                && tryChunkSendSlot(nowTick)) {
            sendBudget = 1;
        } else {
            sendBudget = 0;
        }
        while (sendBudget-- > 0 && (!priorityChunkPk.isEmpty() || !pendingChunkPk.isEmpty())) {
            Object[] item = priorityChunkPk.poll();
            if (item == null) item = pollNearestChunk();
            int dim = (Integer) item[0];
            FullChunkDataPacket pk = (FullChunkDataPacket) item[1];
            String k = dim + ":" + pk.chunkX + "," + pk.chunkZ;
            pendingChunkPkKeys.remove(k);
            priorityChunkKeys.remove(k);
            inChunkDrain = true;
            try {
                for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                    if (dimOf(p.getLevel()) != dim) continue;
                    p.batchDataPacket(pk);
                }
            } finally {
                inChunkDrain = false;
            }
            if (initialBurstRemaining > 0) initialBurstRemaining--;
        }
        if (link != null && link.isConnected()) {
            long now = Server.getInstance().getTick();
            for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                String id = p.getUniqueId().toString();
                int dim = dimOf(p.getLevel());
                double x = p.getX(), y = p.getY(), z = p.getZ();
                double[] last = lastPlayerMove.get(id);
                Integer lastDim = localPlayerDims.get(p.getUniqueId());
                if (last == null || lastDim == null || lastDim != dim
                        || dist2(last, x, y, z, (float) p.getYaw(), (float) p.getPitch()) > 0.0025) {
                    lastPlayerMove.put(id, new double[]{x, y, z, (float) p.getYaw(), (float) p.getPitch()});
                    localPlayerDims.put(p.getUniqueId(), dim);
                    send(SyncMessage.withDim(
                            SyncMessage.playerMove(id, x, y, z, (float) p.getYaw(), (float) p.getPitch()), dim));
                }
                // 传送门检测：脚下踩到门方块（id 90）触发跨维度旅行；
                // 身处原版形状末地门环（12 框架齐全）的内环 3×3 中触发末地旅行
                if (now > portalCooldown.getOrDefault(p.getUniqueId(), 0L)) {
                    Level lv = p.getLevel();
                    int fx = (int) Math.floor(p.getX()), fy = (int) Math.floor(p.getY()), fz = (int) Math.floor(p.getZ());
                    int bid = lv.getBlockIdAt(fx, fy, fz);
                    boolean isEnd = bid != 90 && isEndRingAt(lv, fx, fy, fz);
                    if (bid == 90 || isEnd) {
                        portalCooldown.put(p.getUniqueId(), now + 100); // 5 秒冷却防来回抖动
                        int targetDim;
                        if (isEnd) {
                            // 末地门：主世界 ↔ 末地；落点由 Java 端决定
                            targetDim = dim == 2 ? 0 : 2;
                            send(SyncMessage.dimTravel(id, targetDim, p.getX(), p.getZ(), "end"));
                            getLogger().info(p.getName() + " 进入末地传送门 -> 请求前往 "
                                    + (targetDim == 2 ? "末地" : "主世界"));
                        } else {
                            targetDim = dim == 0 ? 1 : 0;
                            double tx = dim == 0 ? p.getX() / 8 : p.getX() * 8;
                            double tz = dim == 0 ? p.getZ() / 8 : p.getZ() * 8;
                            send(SyncMessage.dimTravel(id, targetDim, tx, tz));
                            getLogger().info(p.getName() + " 进入传送门 -> 请求前往 " + (targetDim == 1 ? "下界" : "主世界")
                                    + " (" + (int) tx + "," + (int) tz + ")");
                        }
                    }
                }
            }
            // 实体扫描（全部维度）；Java 权威，本端实体是对端镜像。
            // 管控策略：只同步在线玩家周围 3×3 区块内的实体，每轮新实体上限 50；
            // 范围外的原生实体直接删除（防消息风暴挤死对端主线程）。
            int budget = 50;
            Set<Entity> toRemove = new HashSet<>();
            for (Level lv : Server.getInstance().getLevels().values()) {
                int dim = dimOf(lv);
                // 收集本维度所有在线玩家所在区块及相邻 8 格（3×3）
                Set<Long> nearChunks = new HashSet<>();
                for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                    if (dimOf(p.getLevel()) != dim) continue;
                    int pcx = p.getFloorX() >> 4, pcz = p.getFloorZ() >> 4;
                    // ±2 区块（5×5，约 32 格）：以玩家当前位置为准，走远 2 个区块后范围外生物才删。
                    // 0.14 老客户端同步实体太多会卡死闪退，范围不宜再大
                    for (int dx = -2; dx <= 2; dx++) {
                        for (int dz = -2; dz <= 2; dz++) {
                            nearChunks.add((((long) (pcx + dx)) << 32) ^ ((pcz + dz) & 0xffffffffL));
                        }
                    }
                }
                for (Entity ent : lv.getEntities()) {
                    if (ent instanceof Player) continue;
                    long eid = ent.getId();
                    int ecx = ent.getFloorX() >> 4, ecz = ent.getFloorZ() >> 4;
                    boolean near = nearChunks.contains((((long) ecx) << 32) ^ (ecz & 0xffffffffL));
                    if (!near) {
                        // 范围外实体一律删除：原生实体和真实镜像实体都清（玩家走开约 3 区块后消失）。
                        // 同时通知 Java 端删掉对应镜像（无掉落）——否则镜像留在 Java 世界
                        // 卡进方块窒息死亡，表现为"猪走远变成猪肉"。
                        toRemove.add(ent);
                        lastEntityMove.remove(eid);
                        String rk = realKeys.remove(eid);
                        if (rk != null) {
                            realEntities.remove(rk);
                            // 记录冷却：该 key 刚被范围清理，短时间内不再实体化，
                            // 否则 Java 端下一条同步消息又生成，生成→清理每秒循环刷包
                            realRespawnCooldown.put(rk, (long) Server.getInstance().getTick());
                            send(SyncMessage.entityDespawn(rk));
                        } else {
                            send(SyncMessage.entityDespawn("nukkit:" + eid));
                        }
                        continue;
                    }
                    if (realKeys.containsKey(eid)) continue; // 范围内的真实镜像实体照常由 Java 驱动
                    double x = ent.getX(), y = ent.getY(), z = ent.getZ();
                    double[] last = lastEntityMove.get(eid);
                    if (last == null) {
                        // 新实体每轮限额，避免世界加载时风暴挤死对端主线程
                        if (budget <= 0) continue;
                        budget--;
                    }
                    if (last == null || dist2(last, x, y, z, (float) ent.getYaw(), (float) ent.getPitch()) > 0.01) {
                        lastEntityMove.put(eid, new double[]{x, y, z, (float) ent.getYaw(), (float) ent.getPitch()});
                        send(SyncMessage.withDim(SyncMessage.entitySpawn("nukkit:" + eid,
                                IdMapper.bedrockEntityToJava(ent.getNetworkId()),
                                x, y, z, (float) ent.getYaw(), (float) ent.getPitch(), (float) ent.getHealth(), ent.getNameTag()), dim));
                    }
                }
            }
            // 遍历结束后统一删除，避免并发修改实体列表
            for (Entity ent : toRemove) {
                broadcastRemoveEntity(ent); // 先通知客户端删贴图，否则贴图残留原地打不到
                try { if (!ent.closed) ent.close(); } catch (Exception ignored) {}
            }
            // 防埋挪位已按用户要求收紧：只在登录出生时检查一次（见 onJoin），
            // 不再每秒例行检查——玩家站在房内被地形覆盖时会被误顶到屋顶（2026-12-27）
            if (now % 20 == 0) {
                for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                    // 单一地形来源补推：玩家所在区块尚未从 Java 同步过时，
                    // 向 Java 端请求该区块；超过 5 秒仍未同步则允许重新请求
                    //（请求/响应可能丢包，永久去重会导致区块永远加载不出来）
                    int dim2 = dimOf(p.getLevel());
                    String key = dim2 + ":" + (p.getFloorX() >> 4) + "," + (p.getFloorZ() >> 4);
                    Long lastReq = requestedChunks.get(key);
                    if (!syncedChunks.contains(key) && (lastReq == null || now - lastReq >= 100)) {
                        requestedChunks.put(key, now);
                        // 连续 2 次请求仍未同步：改发 force=true 强制 Java 端重推，
                        // 绕过其 pushedChunks 去重（该区块可能被"世界未就绪"丢弃过但已标记）
                        int fails = chunkFailCounts.merge(key, 1, Integer::sum);
                        boolean force = fails >= 2;
                        if (force) getLogger().info("[BridgeSync] 区块 " + key + " 连续 " + fails
                                + " 次未同步，强制重推");
                        send(SyncMessage.withDim(SyncMessage.syncRequest(1,
                                p.getFloorX() >> 4, p.getFloorZ() >> 4, force), dim2));
                    }
                }
                // 客户端请求的区块限速补齐：每秒最多 4 个，且只补仍在玩家
                // 视距（±4 区块）内的，走远的不补——地形线性展开不洪泛
                int reqBudget = 4;
                while (reqBudget-- > 0 && !pendingChunkReqs.isEmpty()) {
                    int[] rc = pendingChunkReqs.poll();
                    String rk = rc[0] + ":" + rc[1] + "," + rc[2];
                    pendingChunkReqKeys.remove(rk);
                    if (syncedChunks.contains(rk)) continue;
                    boolean wanted = false;
                    for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                        if (dimOf(p.getLevel()) != rc[0]) continue;
                        int dx = (p.getFloorX() >> 4) - rc[1], dz = (p.getFloorZ() >> 4) - rc[2];
                        if (Math.abs(dx) <= 4 && Math.abs(dz) <= 4) { wanted = true; break; }
                    }
                    if (!wanted) continue;
                    requestedChunks.put(rk, now);
                    send(SyncMessage.withDim(SyncMessage.syncRequest(1, rc[1], rc[2], false), rc[0]));
                }
            }
            // 每 20 秒把在线玩家的位置/背包落盘：Nukkit 的 save-all 只存地形不存玩家，
            // 玩家数据只在退出时写盘；若玩家长期在线，换棒恢复存档后会
            // 被送回上次退出时的位置（表现为"坐标总被传回出生点"）
            if (now - lastPlayerSaveTick >= 400) {
                lastPlayerSaveTick = now;
                for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                    try { p.save(); } catch (Exception ignored) {}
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

    // 同步消息在网络线程到达；0.14.3 的 Level.tick 遍历实体表，
    // 网络线程里直接 spawn/close 实体会触发 ConcurrentModificationException，
    // 因此统一调度到主线程处理（与 Java 侧一致）。
    private void onSyncMessage(JsonObject m) {
        try {
            Server.getInstance().getScheduler().scheduleTask(() -> {
                try {
                    handleSyncMessage(m);
                } catch (Throwable t) {
                    getLogger().warning("[BridgeSync] handleSyncMessage 异常: " + t);
                }
            });
        } catch (Throwable ignored) {}
    }

    private void handleSyncMessage(JsonObject m) {
        String t = SyncMessage.t(m);
        switch (t) {
            case "HELLO": {
                String side = SyncMessage.s(m, "side");
                getLogger().info("对端服务端已握手: " + side);
                // 对端（重）连上来：本端已同步的区块状态可能已与对端脱节
                //（对端重启后 pushedChunks 清空，不会再推这些区块），
                // 必须清空本端同步记录，让对端按当前会话重新全量同步，
                // 否则表现为"一个区块都加载不出来"（2026-12-27 单独重启基岩端后全图空白）
                syncedChunks.clear();
                // 链路建立后：上报在线玩家 + 请求地形同步
                for (Player p : Server.getInstance().getOnlinePlayers().values()) {
                    send(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                            p.getX(), p.getY(), p.getZ(), (float) p.getYaw(), (float) p.getPitch(), (float) p.getHealth()));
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
                int dim = SyncMessage.dimOf(m);
                Virtual v = new Virtual(EID.incrementAndGet(), 63, name, uuidOf(id),
                        SyncMessage.d(m, "x"), SyncMessage.d(m, "y"), SyncMessage.d(m, "z"),
                        SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch"));
                v.dim = dim;
                remotePlayers.put(id, v);
                // 先挂在线列表（列表先于实体，客户端按此顺序处理），再生成实体
                broadcast(buildPlayerListAdd(v), -1);
                broadcast(buildAddPlayer(v), dim);
                getLogger().info("Java 玩家进入: " + name + " dim=" + dim);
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
                    broadcast(pk, -1);
                    broadcast(buildPlayerListRemove(v.uuid), -1);
                    Server.getInstance().broadcastMessage("§b[Java] " + v.name + " 退出了游戏");
                }
                break;
            }
            case "PLAYER_MOVE": {
                String id = SyncMessage.s(m, "id");
                Virtual v = remotePlayers.get(id);
                if (v != null) {
                    int dim = SyncMessage.dimOf(m);
                    if (v.dim != dim) {
                        // Java 玩家换维度：所有基岩端移除旧镜像，同维度客户端重见
                        broadcastRemovePlayer(v);
                        v.dim = dim;
                        v.x = SyncMessage.d(m, "x");
                        v.y = SyncMessage.d(m, "y");
                        v.z = SyncMessage.d(m, "z");
                        v.yaw = SyncMessage.f(m, "yaw");
                        v.pitch = SyncMessage.f(m, "pitch");
                        broadcast(buildAddPlayer(v), dim);
                    } else {
                        v.x = SyncMessage.d(m, "x");
                        v.y = SyncMessage.d(m, "y");
                        v.z = SyncMessage.d(m, "z");
                        v.yaw = SyncMessage.f(m, "yaw");
                        v.pitch = SyncMessage.f(m, "pitch");
                        MovePlayerPacket pk = new MovePlayerPacket();
                        pk.eid = v.eid;
                        pk.x = (float) v.x; pk.y = (float) v.y; pk.z = (float) v.z;
                        pk.yaw = v.yaw; pk.headYaw = v.yaw; pk.pitch = v.pitch;
                        pk.mode = MovePlayerPacket.MODE_NORMAL;
                        broadcast(pk, dim);
                    }
                }
                break;
            }
            case "ENTITY_SPAWN": {
                String key = SyncMessage.s(m, "key");
                int dim = SyncMessage.dimOf(m);
                // Java 侧实体坐标就是脚底位置，不需要减视高（视高约定只用于玩家）
                double x = SyncMessage.d(m, "x"), y = SyncMessage.d(m, "y"), z = SyncMessage.d(m, "z");
                float yaw = SyncMessage.f(m, "yaw"), pitch = SyncMessage.f(m, "pitch");
                // 区块地形尚未从 Java 同步时挂起生成：否则生物会落在原生地形上
                // （与 Java 高度不符，表现为从天而降），地形同步后又被埋进方块
                // （不动、打不着）。挂起到地形同步后再补生成。
                int scx = ((int) x) >> 4, scz = ((int) z) >> 4;
                if (!syncedChunks.contains(dim + ":" + scx + "," + scz)) {
                    pendingSpawns.put(key, m);
                    break;
                }
                pendingSpawns.remove(key);
                Entity real = realEntities.get(key);
                if (real != null) {
                    if (real.closed) {
                        // 实体已随区块卸载被关闭，清理映射，等待下一条消息重建
                        realEntities.remove(key);
                        realKeys.remove(real.getId());
                        // 冷却：刚被卸载/关闭的 key 短期内不再实体化，防生成→关闭循环
                        realRespawnCooldown.put(key, (long) Server.getInstance().getTick());
                        break;
                    }
                    // 镜像生物换维度：关闭旧的，走下面流程重建
                    int oldDim = dimOf(real.getLevel());
                    if (oldDim != dim) {
                        realEntities.remove(key);
                        realKeys.remove(real.getId());
                        if (!real.closed) real.close();
                        real = null;
                    } else {
                        // 已有真实实体：Nukkit 0.14 实体没有本地 AI（EntityPig 等只有
                        // initEntity/getName，无 onUpdate 行为），必须由 Java 位置驱动行走。
                        // 超过 0.5 格才更新，避免原地抖动；同时显式广播移动包保证客户端可见。
                        double dx = real.getX() - x, dy = real.getY() - y, dz = real.getZ() - z;
                        if (dx * dx + dy * dy + dz * dz > 0.25) {
                            // 目标点被埋时不硬拉回 Java 位置：否则实体化→闷死→重发
                            // ENTITY_SPAWN→再实体化的死循环（2026-12-26 猪集体底下卡死冒猪肉）
                            double uy = unburyY(levelOf(dim), x, y, z);
                            if (!Double.isNaN(uy)) {
                                real.teleport(new Vector3(x, uy, z));
                                broadcastMoveReal(real, x, uy, z, yaw, pitch, dim);
                            }
                        }
                        break;
                    }
                }
                // 附近没有玩家时不实体化：否则生物在无人区块反复生成→区块卸载
                // →实体关闭→下一条 ENTITY_MOVE 再重建，客户端表现为生物不断冒出。
                // 范围必须与范围清理一致（真实实体清理 = 玩家 ±2 区块 5×5）：
                // 此前用视距 9 区块放行，2~9 区块之间的生物生成后立刻被清理删掉，
                // 下一条同步消息再生成，每秒循环刷包把客户端卡死（2026-12-27 猪卡死刷猪肉）。
                boolean near5x5 = nearAnyPlayerRadius(x, z, dim, 2);
                boolean near3x3 = nearAnyPlayer3x3(x, z, dim);
                if (!near5x5 && !near3x3) {
                    break;
                }
                // 冷却期：该 key 的真实实体刚被移除/关闭（范围清理、死亡、区块卸载），
                // 10 秒内不再实体化，改走贴图镜像（无 AI 无掉落），打断任何残余循环
                int nowTickCd = Server.getInstance().getTick();
                Long cdAt = realRespawnCooldown.get(key);
                boolean spawnCooled = cdAt != null && nowTickCd - cdAt < 200;
                // 总数上限：该维度生物（真实+贴图镜像）已达上限时不再新增，
                // 防止进服瞬间 Java 端存量生物一波波涌上来刷屏（2026-12-26 用户反馈）。
                boolean atTotalCap = countMobsInDim(dim) >= MOB_TOTAL_CAP;
                // 生物密度上限：附近同类型生物已达上限时不再实体化也不贴图，
                // 防止镜像往返导致生物无限堆积（2026-12-26 冒猪事件）。
                String capType = REAL_TYPES.get(String.valueOf(SyncMessage.s(m, "type")).toLowerCase());
                if (capType != null && nearbyRealCount(levelOf(dim), capType, x, y, z) >= MOB_DENSITY_CAP) {
                    break;
                }
                // 尝试实体化：生成 Nukkit 真实实体（有 AI、可击杀、有掉落）。
                // 仅限玩家 5×5 内（与清理范围一致）且不在冷却期
                if (!spawnCooled && near5x5 && !atTotalCap
                        && spawnReal(key, SyncMessage.s(m, "type"), x, y, z, yaw, dim)) {
                    break;
                }
                // 无法实体化的类型 → 贴图镜像（仅玩家 3×3 内，与镜像清理范围一致）
                if (!near3x3) {
                    break;
                }
                Virtual v = remoteEntities.get(key);
                if (v == null) {
                    if (atTotalCap) break; // 总数已达上限，不再新增镜像
                    int type = IdMapper.javaEntityToBedrock(SyncMessage.s(m, "type"));
                    v = new Virtual(EID.incrementAndGet(), type, SyncMessage.s(m, "name"), null,
                            x, y, z, yaw, pitch);
                    v.dim = dim;
                    remoteEntities.put(key, v);
                    broadcast(buildAddEntity(v), dim);
                } else {
                    v.dim = dim;
                    v.x = x; v.y = y; v.z = z; v.yaw = yaw; v.pitch = pitch;
                    broadcast(buildMoveEntity(v), dim);
                }
                break;
            }
            case "ENTITY_MOVE": {
                String key = SyncMessage.s(m, "key");
                int dim = SyncMessage.dimOf(m);
                Entity real = realEntities.get(key);
                if (real != null) {
                    if (real.closed) {
                        realEntities.remove(key);
                        realKeys.remove(real.getId());
                        // 冷却：刚被卸载/关闭的 key 短期内不再实体化，防生成→关闭循环
                        realRespawnCooldown.put(key, (long) Server.getInstance().getTick());
                        break;
                    }
                    double x = SyncMessage.d(m, "x"), y = SyncMessage.d(m, "y"), z = SyncMessage.d(m, "z");
                    float yaw = SyncMessage.f(m, "yaw"), pitch = SyncMessage.f(m, "pitch");
                    double dx = real.getX() - x, dy = real.getY() - y, dz = real.getZ() - z;
                    if (dx * dx + dy * dy + dz * dz > 0.25) {
                        // 同 ENTITY_SPAWN：目标点被埋时不硬拉回 Java 位置，防闷死循环
                        double uy = unburyY(levelOf(dim), x, y, z);
                        if (!Double.isNaN(uy)) {
                            real.teleport(new Vector3(x, uy, z));
                            broadcastMoveReal(real, x, uy, z, yaw, pitch, dim);
                        }
                    }
                    break;
                }
                Virtual v = remoteEntities.get(key);
                if (v != null) {
                    v.dim = dim;
                    v.x = SyncMessage.d(m, "x");
                    v.y = SyncMessage.d(m, "y");
                    v.z = SyncMessage.d(m, "z");
                    v.yaw = SyncMessage.f(m, "yaw");
                    v.pitch = SyncMessage.f(m, "pitch");
                    broadcast(buildMoveEntity(v), dim);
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
                    broadcast(pk, v.dim);
                }
                break;
            }
            case "CHAT": {
                String name = SyncMessage.s(m, "name");
                String msg = SyncMessage.s(m, "msg");
                Server.getInstance().broadcastMessage("§b[Java] §f" + name + "§7: " + msg);
                break;
            }
            case "DEATH": {
                // Java 端死亡播报原样转发给基岩玩家（Java 端已原生广播）
                String text = SyncMessage.s(m, "text");
                if (!text.isEmpty()) Server.getInstance().broadcastMessage(text);
                break;
            }
            case "SPAWN": {
                // 重生点同步：以 Java 主世界出生点为唯一重生点
                Level ow = Server.getInstance().getDefaultLevel();
                if (ow != null) {
                    Vector3 sp = new Vector3(SyncMessage.d(m, "x"), SyncMessage.d(m, "y"), SyncMessage.d(m, "z"));
                    ow.setSpawnLocation(sp);
                    getLogger().info("[BridgeSync] 重生点已同步: " + sp.getFloorX() + "," + sp.getFloorY() + "," + sp.getFloorZ());
                }
                break;
            }
            case "BLOCK_CHANGE": {
                int x = SyncMessage.i(m, "x"), y = SyncMessage.i(m, "y"), z = SyncMessage.i(m, "z");
                int state = SyncMessage.i(m, "state");
                int dim = SyncMessage.dimOf(m);
                // 权威方块已变化，清掉旧登记（若是新版本方块，Java 端会随后补发 UNK_BLOCK）
                unknownBlocks.remove(dim + ":" + x + "," + y + "," + z);
                int packed = mapper.stateToBedrock(state);
                int id = packed >>> 4, meta = packed & 0x0F;
                Level level = levelOf(dim);
                if (level == null) break;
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
                broadcast(pk, dim);
                break;
            }
            case "UNK_BLOCK": {
                // Java 端登记的新版本方块（0.14 无贴图，显示为兜底石头）
                int x = SyncMessage.i(m, "x"), y = SyncMessage.i(m, "y"), z = SyncMessage.i(m, "z");
                unknownBlocks.put(SyncMessage.dimOf(m) + ":" + x + "," + y + "," + z, SyncMessage.s(m, "name"));
                break;
            }
            case "DAMAGE": {
                String target = SyncMessage.s(m, "target");
                float amount = SyncMessage.f(m, "amount");
                if (target.startsWith("nukkit:")) {
                    long eid = Long.parseLong(target.substring(7));
                    Entity ent = findEntityByEid(eid);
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
                        // 走 attack 而非 setHealth：客户端能看到受击变红，死亡也走原生流程
                        p.attack(new EntityDamageEvent(p, EntityDamageEvent.CAUSE_ENTITY_ATTACK, amount));
                    }
                }
                break;
            }
            case "CHUNK": {
                applyChunk(SyncMessage.i(m, "cx"), SyncMessage.i(m, "cz"), SyncMessage.s(m, "data"), SyncMessage.dimOf(m));
                break;
            }
            case "SYNC_REQUEST": {
                if ("nukkit".equals(worldAuthority)) {
                    sendChunksAroundSpawn(Math.min(6, SyncMessage.i(m, "radius")));
                }
                break;
            }
            case "DIM_READY": {
                // Java 端已就绪落点：把踩门的基岩玩家切到目标维度
                Player p = findPlayer(UUID.fromString(SyncMessage.s(m, "id")));
                int dim = SyncMessage.i(m, "dim");
                if (p == null) break;
                teleportLocalCrossDim(p, dim, SyncMessage.d(m, "x"), SyncMessage.d(m, "y"), SyncMessage.d(m, "z"));
                getLogger().info(p.getName() + " 已传送到 " + (dim == 1 ? "下界" : "主世界")
                        + " (" + (int) SyncMessage.d(m, "x") + "," + (int) SyncMessage.d(m, "y")
                        + "," + (int) SyncMessage.d(m, "z") + ")");
                break;
            }
            case "PLAYER_DIM": {
                // 对端真实玩家换维度：更新镜像维度并刷新可见性
                String id = SyncMessage.s(m, "id");
                Virtual v = remotePlayers.get(id);
                if (v != null) {
                    int dim = SyncMessage.i(m, "dim");
                    broadcastRemovePlayer(v);
                    v.dim = dim;
                    broadcast(buildAddPlayer(v), dim);
                }
                break;
            }
            default:
                break;
        }
    }

    /** 检查玩家是否被埋进实体方块（脚或头），是则挪到所在列最高实体方块的表面。
     *  覆盖地形、登录出生、每秒例行检查共用此逻辑，保证任何情况下玩家都不会卡在方块里。 */
    /** 检查玩家脚部 (fx,fy,fz) 是否位于完整原版末地门环的内环 3×3 内：
     *  框架与脚同层（内环空气，玩家自建门）或框架在脚下一层（内环羊毛/实心，回程门）。 */
    private static boolean isEndRingAt(Level lv, int fx, int fy, int fz) {
        if (fy <= 0) return false;
        for (int cy = fy; cy >= fy - 1; cy--) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (isEndRingCenter(lv, fx + dx, cy, fz + dz)) return true;
                }
            }
        }
        return false;
    }

    private static boolean isEndRingCenter(Level lv, int cx, int cy, int cz) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int cheb = Math.max(Math.abs(dx), Math.abs(dz));
                if (cheb != 2) continue;
                if (Math.abs(dx) == 2 && Math.abs(dz) == 2) continue; // 四角无框架
                if (lv.getBlockIdAt(cx + dx, cy, cz + dz) != 120) return false;
            }
        }
        return true;
    }

    private void checkUnbury(Player p) {
        Level level = p.getLevel();
        int px = p.getFloorX(), pz = p.getFloorZ();
        int fy = p.getFloorY();
        int feet = level.getBlockIdAt(px, fy, pz);
        int head = level.getBlockIdAt(px, fy + 1, pz);
        if (isPassable(feet) && isPassable(head)) return;
        // 在水里/岩浆里不算被埋，不做处理
        if (isLiquid(feet) || isLiquid(head)) return;
        int top = 127;
        while (top > 0 && isPassable(level.getBlockIdAt(px, top, pz))) top--;
        // 表面比脚高出太多（>12 格）说明地形数据异常，不硬拉，
        // 避免把玩家"弹射上天"；等区块数据修正后自然恢复
        if (top + 1 - fy > 12) {
            getLogger().warning("[BridgeSync] 玩家 " + p.getName() + " 所在列表面 y=" + (top + 1)
                    + " 距脚 y=" + fy + " 相差过大，跳过挪位（疑似异常地形）");
            return;
        }
        p.teleportImmediate(new Location(p.getX(), top + 1.01, p.getZ(), p.getYaw(), p.getPitch(), level));
        // 同一目标 3 秒内不重复挪：客户端地形可能与服务端差一格，反复挪只会
        // 来回转视角+循环传送（2026-12-27 用户报告），宁可交给客户端位置
        long nowTick = Server.getInstance().getTick();
        double[] last = lastUnbury.get(p.getName());
        if (last != null && nowTick - (long) last[0] < 60
                && Math.abs(last[1] - (top + 1.01)) < 0.5
                && (int) last[2] == px && (int) last[3] == pz) {
            return;
        }
        lastUnbury.put(p.getName(), new double[]{nowTick, top + 1.01, px, pz});
        // 客户端地形落后于服务端（差一格就会反复判埋）：把脚下区块重发给客户端，
        // 两边地形对齐后就不会再循环；同时解除呆住暂停让重发区块能立刻出去
        int pdim = dimOf(level);
        BaseFullChunk pchunk = level.getChunk(px >> 4, pz >> 4, false);
        if (pchunk != null) {
            FullChunkDataPacket rpk = new FullChunkDataPacket();
            rpk.chunkX = px >> 4;
            rpk.chunkZ = pz >> 4;
            rpk.order = 0;
            rpk.data = serializeChunkNative(pchunk);
            priorityChunkPk.add(new Object[]{pdim, rpk});
            lastMoveTick = nowTick;
        }
        getLogger().info("[BridgeSync] 玩家 " + p.getName() + " 被埋在 (" + px + "," + fy + "," + pz
                + ") 方块 " + feet + "/" + head + "，已挪到表面 y=" + (top + 1));
    }

    private static boolean isPassable(int id) {
        // 只有碰撞盒占满整格的方块才算"埋人"：台阶(44)/栅栏(85)/门/雪层等半高或
        // 薄方块，玩家可以正常站在里面或上面——按实心判断会把站在村庄台阶、
        // 栅栏上的玩家反复挪到表面，造成来回转视角+循环传送（2026-12-27 用户报告）。
        // 旧写法只放行草丛/花/火把等，漏掉了所有非整格方块。
        return !isFullSolid(id);
    }

    /** 该方块的碰撞盒是否占满整格（相对方块自身坐标 0..1） */
    private static boolean isFullSolid(int id) {
        if (id == 0 || isLiquid(id)) return false;
        try {
            cn.nukkit.block.Block b = cn.nukkit.block.Block.get(id);
            if (!b.isSolid()) return false;
            cn.nukkit.math.AxisAlignedBB bb = b.getBoundingBox();
            if (bb == null) return false;
            return bb.minX <= 0.001 && bb.maxX >= 0.999
                    && bb.minZ <= 0.001 && bb.maxZ >= 0.999
                    && bb.minY <= 0.001 && bb.maxY >= 0.999;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLiquid(int id) {
        return id == 8 || id == 9 || id == 10 || id == 11;
    }

    /**
     * 生物防埋检查（与玩家 checkUnbury 同口径）：目标点脚底(y)或头部(y+1)
     * 所在列为实心方块时，返回该列表面 y（top+1.01，偏差 ≤12 格）；
     * 偏差过大说明地形数据异常，返回 NaN（禁止挪动/实体化）；
     * 未被埋返回原 y。level 为 null 时返回原 y（无法判断则不拦截）。
     */
    private double unburyY(Level level, double x, double y, double z) {
        if (level == null) return y;
        int px = (int) Math.floor(x), pz = (int) Math.floor(z);
        int fy = (int) Math.floor(y);
        int feet = level.getBlockIdAt(px, fy, pz);
        int head = level.getBlockIdAt(px, fy + 1, pz);
        if (isPassable(feet) && isPassable(head)) return y;
        // 在水里/岩浆里不算被埋，不做处理
        if (isLiquid(feet) || isLiquid(head)) return y;
        int top = 127;
        while (top > 0 && isPassable(level.getBlockIdAt(px, top, pz))) top--;
        // 表面比脚高出太多（>12 格）说明地形数据异常，不硬挪，
        // 避免把生物"弹射上天"；等区块数据修正后自然恢复
        if (top + 1 - fy > 12) return Double.NaN;
        return top + 1.01;
    }

    private void applyChunk(int cx, int cz, String dataB64, int dim) {
        try {
            byte[] columns = BedrockChunkCodec.decompressB64(dataB64);
            int[] blocks = BedrockChunkCodec.decode(columns);
            // 全空气的区块不是真实地形（多为对端未生成区域的空记录），
            // 应用它会在本地世界砸出"虚空洞"，直接丢弃
            boolean allAir = true;
            for (int i = 0; i < blocks.length; i++) {
                if (blocks[i] != 0) { allAir = false; break; }
            }
            if (allAir) {
                getLogger().warning("收到全空气区块 (" + cx + "," + cz + ") dim=" + dim + "，已丢弃");
                return;
            }
            Level level = levelOf(dim);
            if (level == null) {
                getLogger().warning("维度 " + dim + " 世界未就绪，丢弃区块 (" + cx + "," + cz + ")");
                return;
            }
            BaseFullChunk chunk = level.getChunk(cx, cz, true);
            if (chunk == null) return;
            // 区块地形是权威快照：先清该区块的旧登记（Java 端随后会重发 UNK_BLOCK）
            String prefix = dim + ":";
            int bx = cx << 4, bz = cz << 4;
            unknownBlocks.entrySet().removeIf(en -> {
                String k = en.getKey();
                if (!k.startsWith(prefix)) return false;
                int c1 = k.indexOf(',', prefix.length());
                int c3 = k.lastIndexOf(',');
                try {
                    int x = Integer.parseInt(k.substring(prefix.length(), c1));
                    int z = Integer.parseInt(k.substring(c3 + 1));
                    return (x >> 4) == cx && (z >> 4) == cz && x >= bx && x < bx + 16 && z >= bz && z < bz + 16;
                } catch (NumberFormatException nfe) {
                    return false;
                }
            });
            suppressBlockEvents = true;
            try {
                for (int i = 0; i < blocks.length; i++) {
                    // 编解码约定 blocks[y*256 + z*16 + x]（见 BedrockChunkCodec）
                    int y = i >>> 8, rem = i & 0xFF;
                    int z = rem >>> 4, x = rem & 0x0F;
                    chunk.setBlock(x, y, z, blocks[i] >>> 4, blocks[i] & 0x0F);
                }
            } finally {
                suppressBlockEvents = false;
            }
            // 防埋挪位只在登录出生时做一次（用户 2026-12-27 指示），
            // 区块覆盖后不再检查挪位：玩家站在房内被新地形覆盖时会被误顶到屋顶
            // 刷新已加载该区块的客户端（只发给同维度玩家）。
            // 注意：不能直接回传 Java 端的 82432 字节 columns——0.14 客户端期望
            // 原生发块格式（内存原始数组 + extraData 段 + 方块实体 NBT），
            // 这里按原生格式重新序列化（见 serializeChunkNative 注释）。
            FullChunkDataPacket pk = new FullChunkDataPacket();
            // 本服务器世界为 McRegion provider（region 目录 .mcr 文件，level.dat 无 Format 键）。
            // 反汇编实锤：mcregion/Chunk 内部数组为 x 优先列格式（getBlockId 用
            // (x<<11)|(z<<7)|y 索引，加载时从 NBT 原样入内存不转置），
            // McRegion.requestChunkTask 把这些原始数组直接写包，并经
            // Level.chunkRequestCallback(II[B) 固定传 order=0（Anvil 路径才是 order=1）。
            // serializeChunkNative 输出的正是这些原始数组，因此 order 必须为 0。
            pk.chunkX = cx; pk.chunkZ = cz; pk.order = 0; pk.data = serializeChunkNative(chunk);
            // 先标记再广播：本插件发出的区块包在 DataPacketSendEvent 里放行
            syncedChunks.add(dim + ":" + cx + "," + cz);
            chunkFailCounts.remove(dim + ":" + cx + "," + cz); // 同步成功，重置强制重推计数
            // 地形就位后补生成此前挂起的实体（同线程调度，无并发问题）
            if (!pendingSpawns.isEmpty()) {
                List<String> ready = new ArrayList<>();
                for (Map.Entry<String, JsonObject> en : pendingSpawns.entrySet()) {
                    JsonObject pm = en.getValue();
                    int pdim = SyncMessage.dimOf(pm);
                    if (pdim == dim
                            && (((int) SyncMessage.d(pm, "x")) >> 4) == cx
                            && (((int) SyncMessage.d(pm, "z")) >> 4) == cz) {
                        ready.add(en.getKey());
                    }
                }
                for (String k : ready) {
                    JsonObject pm = pendingSpawns.remove(k);
                    // 不再同帧全部生成：入队分帧生成，摊平实体包突发
                    deferredSpawns.add(pm);
                }
                if (!ready.isEmpty()) {
                    getLogger().info("区块 (" + cx + "," + cz + ") 地形同步，挂起生物 " + ready.size() + " 只转入分帧生成");
                }
            }
            // 发送必须走 batchDataPacket（BATCH 压缩封装），与 Nukkit 原生
            // Player.sendChunk 完全一致；裸发 FullChunkDataPacket 客户端无法正确处理。
            // 不直接发：进服时 Java 一次补推 49 个区块，客户端（低端机）一帧内
            // 解析 4MB 区块数据会卡死（ANR）。入队由 tick 限速发送。
            String pkKey = dim + ":" + cx + "," + cz;
            if (priorityChunkKeys.contains(pkKey)) {
                priorityChunkPk.add(new Object[]{dim, pk});
            } else {
                pendingChunkPk.add(new Object[]{dim, pk});
            }
            chunkBroadcastCount++;
            if (chunkBroadcastCount % 50 == 1) {
                getLogger().info("[BridgeSync] 区块广播 #" + chunkBroadcastCount
                        + " (" + cx + "," + cz + ") dim=" + dim + " len=" + pk.data.length + " (BATCH 封装)");
            }
        } catch (Exception e) {
            getLogger().warning("应用区块失败 dim=" + dim + " (" + cx + "," + cz + "): " + e.getMessage());
        }
    }

    /**
     * 按 Nukkit 0.14.3 客户端实际期望的格式序列化区块。
     * 本服务器为 McRegion provider（region 目录 .mcr 文件），对齐
     * McRegion.requestChunkTask（反汇编核实）：内存原始数组直接写出
     * （ids 为 (x<<11)|(z<<7)|y 的 x 优先列布局，meta 为 ((x<<11)|(z<<7)|y)>>1 半字节），
     * 依次 ids/meta/天光/方块光 + 高度图 256 字节（putByte）+ 生物群系 256×4 字节大端（Binary.writeInt），
     * 末尾追加 extraData 段（LInt 数量 + 每项 LInt key + LShort value）与方块实体 NBT（小端）。
     * 发送时 order=0（Level.chunkRequestCallback(II[B) 固定传 0；Anvil 的 y 优先格式才用 order=1）。
     * 注意：ChunkRequestTask 的缓冲区 82435 < 实际写入 83200，一用就溢出，是死代码，不能作为格式依据。
     */
    private byte[] serializeChunkNative(BaseFullChunk chunk) {
        byte[] ids = chunk.getBlockIdArray();
        byte[] meta = chunk.getBlockDataArray();
        byte[] skyLight = chunk.getBlockSkyLightArray();
        byte[] blockLight = chunk.getBlockLightArray();
        Map<Integer, Integer> extra = chunk.getBlockExtraDataArray();
        BinaryStream extraStream = new BinaryStream();
        extraStream.putLInt(extra == null ? 0 : extra.size());
        if (extra != null) {
            for (Map.Entry<Integer, Integer> e : extra.entrySet()) {
                extraStream.putLInt(e.getKey());
                extraStream.putLShort(e.getValue());
            }
        }
        byte[] blockEntities = new byte[0];
        try {
            List<CompoundTag> tags = new ArrayList<>();
            if (chunk.getBlockEntities() != null) {
                for (Object o : chunk.getBlockEntities().values()) {
                    if (o instanceof BlockEntitySpawnable) {
                        tags.add(((BlockEntitySpawnable) o).getSpawnCompound());
                    }
                }
            }
            if (!tags.isEmpty()) blockEntities = NBTIO.write(tags, ByteOrder.LITTLE_ENDIAN);
        } catch (Exception ignored) {}
        BinaryStream out = new BinaryStream();
        out.put(ids != null ? ids : new byte[32768]);
        out.put(meta != null ? meta : new byte[16384]);
        out.put(skyLight != null ? skyLight : new byte[16384]);
        out.put(blockLight != null ? blockLight : new byte[16384]);
        int[] hm = chunk.getHeightMapArray();
        for (int i = 0; i < 256; i++) {
            out.putByte((byte) ((hm != null && i < hm.length ? hm[i] : 0) & 0xFF));
        }
        int[] bc = chunk.getBiomeColorArray();
        for (int i = 0; i < 256; i++) {
            out.put(Binary.writeInt(bc != null && bc.length == 256 ? bc[i] : 0xFF000000));
        }
        out.put(extraStream.getBuffer());
        out.put(blockEntities);
        return out.getBuffer();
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

    /** 视距半径（区块）：玩家周围该范围内才实体化 Java 生物 */
    private static final int VIEW_RADIUS_CHUNKS = 9;

    /** 生物密度上限：附近同类型生物达到该数量时不再实体化（2026-12-26 冒猪事件） */
    private static final int MOB_DENSITY_CAP = 3;
    /** 密度统计半径（格） */
    private static final double MOB_DENSITY_RADIUS = 16.0;

    /** 统计某维度中以 (x,y,z) 为中心、半径 MOB_DENSITY_RADIUS 内的同类型真实实体数量 */
    private static int nearbyRealCount(Level level, String nukkitName, double x, double y, double z) {
        if (level == null) return 0;
        String cls = "Entity" + nukkitName;
        int n = 0;
        double r2 = MOB_DENSITY_RADIUS * MOB_DENSITY_RADIUS;
        for (Entity e : level.getEntities()) {
            if (e == null || e instanceof Player) continue;
            if (!e.getClass().getSimpleName().equalsIgnoreCase(cls)) continue;
            double dx = e.getX() - x, dy = e.getY() - y, dz = e.getZ() - z;
            if (dx * dx + dy * dy + dz * dz <= r2) n++;
        }
        return n;
    }

    /** 是否有在线玩家在该维度的 (x,z) 附近（视距 + 1 区块内） */
    private boolean nearAnyPlayer(double x, double z, int dim) {
        return nearAnyPlayerRadius(x, z, dim, VIEW_RADIUS_CHUNKS);
    }

    /** 是否有在线玩家在该维度的 (x,z) 附近 ±radius 区块（(2r+1)×(2r+1)）内 */
    private boolean nearAnyPlayerRadius(double x, double z, int dim, int radius) {
        Level lv = levelOf(dim);
        if (lv == null) return false;
        int pcx = ((int) x) >> 4, pcz = ((int) z) >> 4;
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            if (p.getLevel() != lv) continue;
            int dx = (((int) p.getX()) >> 4) - pcx, dz = (((int) p.getZ()) >> 4) - pcz;
            if (Math.abs(dx) <= radius && Math.abs(dz) <= radius) return true;
        }
        return false;
    }

    /**
     * 把 Java 侧生物实体化为 Nukkit 真实实体（有 AI、可击杀、有原生掉落）。
     * 类型不在 REAL_TYPES 内则返回 false，走贴图镜像。
     */
    private boolean spawnReal(String key, String javaType, double x, double y, double z, float yaw, int dim) {
        if (javaType == null) return false;
        String nukkitName = REAL_TYPES.get(javaType.toLowerCase());
        if (nukkitName == null) return false;
        try {
            Level level = levelOf(dim);
            if (level == null) return false;
            BaseFullChunk chunk = level.getChunk(((int) x) >> 4, ((int) z) >> 4, true);
            if (chunk == null) return false;
            // 防埋：目标点在同步地形里是实心方块时，实体化会闷死→Java 重发
            // ENTITY_SPAWN→再实体化的死循环（表现为猪集体底下卡死、猪肉狂掉）。
            // 偏差 ≤12 格挪到列表面；偏差过大禁止实体化，改用贴图镜像兜底。
            double uy = unburyY(level, x, y, z);
            if (Double.isNaN(uy)) {
                Long last = buriedLogAt.get(key);
                long now = System.currentTimeMillis();
                if (last == null || now - last > 60000) {
                    buriedLogAt.put(key, now);
                    getLogger().warning("Java 生物 " + javaType + " [" + key + "] 目标点 ("
                            + ((int) x) + "," + ((int) y) + "," + ((int) z) + ") 被埋且偏差过大，"
                            + "跳过实体化（防闷死循环），改用贴图镜像");
                }
                return false;
            }
            if (uy != y) {
                getLogger().info("Java 生物 " + javaType + " [" + key + "] 目标点被埋，"
                        + "从 y=" + ((int) y) + " 挪到表面 y=" + ((int) uy));
                y = uy;
            }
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

    /** Java 玩家镜像的玩家列表皮肤：原版 Steve 贴图（64x32），0.14 客户端按 Standard_Custom 渲染 */
    private static final String STEVE_SKIN_B64 = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAqHQ3/Kh0N/yQYCP8qHQ3/Kh0N/yQYCP8k"
            + "GAj/HxAL/3VHL/91Ry//dUcv/3VHL/91Ry//dUcv/3VHL/91Ry//AAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAKh0N/yQYCP8vHw//Lx8P/yodDf8kGAj/JBgI/yQYCP91Ry//akAw/4ZTNP9qQDD/hlM0/4ZT"
            + "NP91Ry//dUcv/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACodDf8vHw//Lx8P/yYaCv8qHQ3/JBgI/yQY"
            + "CP8kGAj/dUcv/2pAMP8jIyP/IyMj/yMjI/8jIyP/akAw/3VHL/8AAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAkGAj/Lx8P/yodDf8kGAj/Kh0N/yodDf8vHw//Kh0N/3VHL/9qQDD/IyMj/yMjI/8jIyP/IyMj"
            + "/2pAMP91Ry//AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAKh0N/y8fD/8qHQ3/JhoK/yYaCv8vHw//Lx8P"
            + "/yodDf91Ry//akAw/yMjI/8jIyP/IyMj/yMjI/9qQDD/dUcv/wAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "ACodDf8qHQ3/JhoK/yYaCv8vHw//Lx8P/y8fD/8qHQ3/dUcv/2pAMP8jIyP/IyMj/yMjI/8jIyP/"
            + "Uigm/3VHL/8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAqHQ3/JhoK/y8fD/8pHAz/JhoK/x8QC/8vHw//"
            + "Kh0N/3VHL/9qQDD/akAw/2pAMP9qQDD/akAw/2pAMP91Ry//AAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "Kh0N/ykcDP8mGgr/JhoK/yYaCv8mGgr/Kh0N/yodDf91Ry//dUcv/3VHL/91Ry//dUcv/3VHL/91"
            + "Ry//dUcv/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAoGwr/"
            + "KBsK/yYaCv8nGwv/KRwM/zIjEP8tIBD/LSAQ/y8gDf8rHg3/Lx8P/ygcC/8kGAj/JhoK/yseDf8q"
            + "HQ3/LSAQ/y0gEP8yIxD/KRwM/ycbC/8mGgr/KBsK/ygbCv8qHQ3/Kh0N/yQYCP8qHQ3/Kh0N/yQY"
            + "CP8kGAj/HxAL/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAKBsK/ygbCv8mGgr/JhoK/yweDv8pHAz/Kx4N/zMkEf8r"
            + "Hg3/Kx4N/yseDf8zJBH/QioS/z8qFf8sHg7/KBwL/zMkEf8rHg3/KRwM/yweDv8mGgr/JhoK/ygb"
            + "Cv8oGwr/Kh0N/yQYCP8vHw//Lx8P/yodDf8kGAj/JBgI/yQYCP8AAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACweDv8m"
            + "GAv/JhoK/ykcDP8rHg7/KBsL/yQYCv8pHAz/Kx4N/7aJbP+9jnL/xpaA/72Lcv+9jnT/rHZa/zQl"
            + "Ev8pHAz/JBgK/ygbC/8rHg7/KRwM/yYaCv8mGAv/LB4O/yodDf8vHw//Lx8P/yYaCv8qHQ3/JBgI"
            + "/yQYCP8kGAj/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAoGwr/KBoN/y0dDv8sHg7/KBsK/ycbC/8sHg7/LyIR/6p9"
            + "Zv+0hG3/qn1m/62Abf+cclz/u4ly/5xpTP+caUz/LyIR/yweDv8nGwv/KBsK/yweDv8tHQ7/KBoN"
            + "/ygbCv8kGAj/Lx8P/yodDf8kGAj/Kh0N/yodDf8vHw//Kh0N/wAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAKBsK/ygb"
            + "Cv8oGwr/JhoM/yMXCf+HWDr/nGNF/zooFP+0hG3//////1I9if+1e2f/u4ly/1I9if//////qn1m"
            + "/zooFP+cY0X/h1g6/yMXCf8mGgz/KBsK/ygbCv8oGwr/Kh0N/y8fD/8qHQ3/JhoK/yYaCv8vHw//"
            + "Lx8P/yodDf8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAACgbCv8oGwr/KBoN/yYYC/8sHhH/hFIx/5ZfQf+IWjn/nGNG"
            + "/7N7Yv+3gnL/akAw/2pAMP++iGz/ompH/4BTNP+IWjn/ll9B/4RSMf8sHhH/JhgL/ygaDf8oGwr/"
            + "KBsK/yodDf8qHQ3/JhoK/yYaCv8vHw//Lx8P/y8fD/8qHQ3/AAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAsHg7/KBsK"
            + "/y0dDv9iQy//nWpP/5pjRP+GUzT/dUcv/5BeQ/+WX0D/d0I1/3dCNf93QjX/d0I1/49ePv+BUzn/"
            + "dUcv/4ZTNP+aY0T/nWpP/2JDL/8tHQ7/KBsK/yweDv8qHQ3/JhoK/y8fD/8pHAz/JhoK/x8QC/8v"
            + "Hw//Kh0N/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAhlM0/4ZTNP+aY0T/hlM0/5xnSP+WX0H/ilk7/3RIL/9vRSz/"
            + "bUMq/4FTOf+BUzn/ek4z/4NVO/+DVTv/ek4z/3RIL/+KWTv/n2hJ/5xnSP+aZEr/nGdI/5pjRP+G"
            + "UzT/hlM0/3VHL/8mGgr/JhoK/yYaCv8mGgr/dUcv/4ZTNP8AAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAABWScz/VknM/1ZJzP9WScz/KCgo/ygoKP8oKCj/KCgo/wAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAMzM/3VHL/91Ry//dUcv/3VHL/91Ry//dUcv/wDMzP8AYGD/AGBg/wBg"
            + "YP8AYGD/AGBg/wBgYP8AYGD/AGBg/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAKio"
            + "/wDMzP8AzMz/AKio/2pAMP9RMSX/akAw/1ExJf8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAVknM/1ZJzP9WScz/VknM/ygoKP8o"
            + "KCj/KCgo/ygoKP8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADMzP9qQDD/akAw/2pA"
            + "MP9qQDD/akAw/2pAMP8AzMz/AGBg/wBgYP8AYGD/AGBg/wBgYP8AYGD/AGBg/wBgYP8AAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADMzP8AzMz/AMzM/wDMzP9qQDD/UTEl/2pAMP9RMSX/"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAFZJzP9WScz/VknM/1ZJzP8oKCj/KCgo/ygoKP8oKCj/AAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAzMz/akAw/2pAMP9qQDD/akAw/2pAMP9qQDD/AMzM/wBgYP8AYGD/AGBg"
            + "/wBgYP8AYGD/AGBg/wBgYP8AYGD/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAzMz/"
            + "AMzM/wDMzP8AqKj/UTEl/2pAMP9RMSX/akAw/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABWScz/VknM/1ZJzP9WScz/KCgo/ygo"
            + "KP8oKCj/KCgo/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAMzM/3VHL/91Ry//dUcv"
            + "/3VHL/91Ry//dUcv/wDMzP8AYGD/AGBg/wBgYP8AYGD/AGBg/wBgYP8AYGD/AGBg/wAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAKio/wDMzP8AzMz/AKio/1ExJf9qQDD/UTEl/2pAMP8A"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAwKHL/MChy/yYh"
            + "W/8wKHL/Rjql/0Y6pf9GOqX/Rjql/zAocv8mIVv/MChy/zAocv9GOqX/Rjql/0Y6pf86MYn/AH9/"
            + "/wB/f/8Af3//AFtb/wCZmf8Anp7/gVM5/6JqR/+BUzn/gVM5/wCenv8Anp7/AH9//wB/f/8Af3//"
            + "AH9//wCenv8AqKj/AKio/wCoqP8Ar6//AK+v/wCoqP8AqKj/AH9//wB/f/8Af3//AH9//wCenv8A"
            + "qKj/AK+v/wCoqP8Af3//AH9//wB/f/8Af3//AK+v/wCvr/8Ar6//AK+v/wAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAMChy/yYhW/8mIVv/MChy/0Y6pf9GOqX/Rjql/0Y6pf8wKHL/JiFb"
            + "/zAocv8wKHL/Rjql/0Y6pf9GOqX/Rjql/wB/f/8AaGj/AGho/wB/f/8AqKj/AKio/wCenv+BUzn/"
            + "gVM5/wCenv8Ar6//AK+v/wB/f/8AaGj/AGho/wBoaP8AqKj/AK+v/wCvr/8Ar6//AK+v/wCvr/8A"
            + "qKj/AKio/wBoaP8AaGj/AGho/wB/f/8Ar6//AKio/wCvr/8Anp7/AH9//wBoaP8AaGj/AH9//wCv"
            + "r/8Ar6//AK+v/wCvr/8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADAocv8mIVv/MChy"
            + "/zAocv9GOqX/Rjql/0Y6pf9GOqX/MChy/yYhW/8wKHL/MChy/0Y6pf9GOqX/Rjql/0Y6pf8AaGj/"
            + "AGho/wBoaP8Af3//AK+v/wCvr/8AqKj/AJ6e/wCZmf8AqKj/AK+v/wCvr/8AaGj/AGho/wBoaP8A"
            + "aGj/AK+v/wCvr/8Ar6//AK+v/wCvr/8Ar6//AK+v/wCoqP8Af3//AGho/wBoaP8Af3//AKio/wCv"
            + "r/8Ar6//AK+v/wB/f/8AaGj/AGho/wB/f/8Ar6//AK+v/wCvr/8Ar6//AAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAwKHL/JiFb/zAocv8wKHL/Rjql/0Y6pf9GOqX/Rjql/zAocv8mIVv/"
            + "MChy/zAocv9GOqX/Rjql/0Y6pf9GOqX/AFtb/wBoaP8AaGj/AFtb/wCvr/8Ar6//AK+v/wCenv8A"
            + "mZn/AK+v/wCvr/8Ar6//AFtb/wBoaP8AaGj/AFtb/wCvr/8Ar6//AJmZ/wCvr/8AqKj/AJmZ/wCv"
            + "r/8AqKj/AH9//wBoaP8AaGj/AH9//wCenv8Ar6//AK+v/wCenv8Af3//AGho/wBoaP8Af3//AK+v"
            + "/wCvr/8Ar6//AK+v/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAMChy/yYhW/8wKHL/"
            + "MChy/0Y6pf9GOqX/Rjql/0Y6pf8wKHL/MChy/yYhW/8wKHL/OjGJ/zoxif86MYn/OjGJ/wBoaP8A"
            + "W1v/AFtb/wBbW/8AmZn/AJmZ/wCvr/8Ar6//AJmZ/wCvr/8AmZn/AJmZ/wBbW/8AW1v/AFtb/wBb"
            + "W/8Ar6//AKio/wCZmf8Ar6//AKio/wCZmf8Ar6//AK+v/5ZfQf+WX0H/ll9B/4dVO/+qfWb/qn1m"
            + "/6p9Zv+qfWb/h1U7/5ZfQf+WX0H/ll9B/6p9Zv+qfWb/qn1m/6p9Zv8AAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAADAocv8mIVv/MChy/zAocv9GOqX/OjGJ/zoxif9GOqX/MChy/yYhW/8m"
            + "IVv/MChy/zoxif86MYn/OjGJ/zoxif8AW1v/AFtb/wBbW/8AaGj/AJmZ/wCZmf8Ar6//AKio/wCZ"
            + "mf8Ar6//AKio/wCZmf8AaGj/AFtb/wBbW/8AaGj/AK+v/wCZmf8AmZn/AK+v/wCoqP8AmZn/AKio"
            + "/wCvr/+WX0H/ll9B/5ZfQf+HVTv/qn1m/5ZvW/+qfWb/qn1m/5ZfQf+HVTv/ll9B/5ZfQf+qfWb/"
            + "qn1m/6p9Zv+qfWb/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAwKHL/JiFb/zAocv8w"
            + "KHL/Rjql/0Y6pf9GOqX/Rjql/zAocv8mIVv/MChy/zAocv9GOqX/Rjql/0Y6pf9GOqX/AGho/wBb"
            + "W/8AW1v/AGho/wCZmf8Ar6//AK+v/wCZmf8AqKj/AK+v/wCoqP8AmZn/AGho/wBbW/8AaGj/AGho"
            + "/wCvr/8AqKj/AJmZ/wCoqP8Ar6//AJmZ/wCZmf8Ar6//h1U7/5ZfQf+WX0H/h1U7/6p9Zv+Wb1v/"
            + "qn1m/5ZvW/+WX0H/h1U7/5ZfQf+WX0H/qn1m/5ZvW/+Wb1v/qn1m/wAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAMChy/zAocv8wKHL/MChy/0Y6pf9GOqX/Rjql/0Y6pf8wKHL/JiFb/zAo"
            + "cv8wKHL/Rjql/0Y6pf9GOqX/Rjql/wB/f/8AaGj/AGho/wB/f/8AmZn/AK+v/wCvr/8AmZn/AKio"
            + "/wCvr/8AqKj/AJmZ/wB/f/8AaGj/AGho/wBoaP8Ar6//AK+v/wCZmf8AqKj/AK+v/wCZmf8AmZn/"
            + "AK+v/4dVO/+WX0H/ll9B/5ZfQf+qfWb/qn1m/6p9Zv+Wb1v/ll9B/4dVO/+WX0H/h1U7/6p9Zv+q"
            + "fWb/qn1m/6p9Zv8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADAocv8wKHL/MChy/zAo"
            + "cv9GOqX/Rjql/0Y6pf9GOqX/MChy/zAocv8wKHL/MChy/0Y6pf9GOqX/Rjql/0Y6pf8Af3//AGho"
            + "/wBoaP8Af3//AK+v/wCvr/8Ar6//AJmZ/wCoqP8Ar6//AK+v/wCZmf8Af3//AGho/wBoaP8Af3//"
            + "AK+v/wCvr/8Ar6//AK+v/wCvr/8Ar6//AK+v/wCvr/+HVTv/ll9B/4dVO/+WX0H/qn1m/6p9Zv+q"
            + "fWb/lm9b/5ZfQf+WX0H/ll9B/4dVO/+qfWb/qn1m/6p9Zv+qfWb/AAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAA/Pz//Pz8//zAocv8wKHL/Rjql/0Y6pf9GOqX/Rjql/zAocv8wKHL/Pz8/"
            + "/z8/P/9ra2v/a2tr/2tra/9ra2v/AH9//wBoaP8Af3//AH9//wCZmf8AmZn/AJmZ/wCoqP8Ar6//"
            + "AKio/wCvr/8AmZn/AH9//wBoaP8AaGj/AH9//wCZmf8AmZn/AJmZ/wCvr/8AmZn/AJmZ/wCvr/8A"
            + "qKj/ll9B/5ZfQf+HVTv/ll9B/6p9Zv+qfWb/qn1m/6p9Zv+WX0H/ll9B/5ZfQf+WX0H/qn1m/5Zv"
            + "W/+qfWb/lm9b/wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAPz8//z8/P/8/Pz//Pz8/"
            + "/2tra/9ra2v/a2tr/2tra/8/Pz//Pz8//z8/P/8/Pz//a2tr/2tra/9ra2v/a2tr/zAocv8mIVv/"
            + "MChy/yYhW/9GOqX/Rjql/0Y6pf9GOqX/Rjql/zoxif8Ar6//AJmZ/wB/f/8mIVv/JiFb/zAocv9G"
            + "OqX/OjGJ/zoxif8AqKj/AJmZ/wCZmf86MYn/Rjql/5ZfQf+WX0H/h1U7/5ZfQf+qfWb/qn1m/5Zv"
            + "W/+qfWb/h1U7/5ZfQf+HVTv/ll9B/6p9Zv+Wb1v/qn1m/5ZvW/8AAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAD8/P/8/Pz//Pz8//z8/P/9ra2v/a2tr/2tra/9ra2v/Pz8//z8/P/8/Pz//"
            + "Pz8//2tra/9ra2v/a2tr/2tra/8wKHL/JiFb/zAocv8wKHL/Rjql/0Y6pf9GOqX/Rjql/0Y6pf9G"
            + "OqX/OjGJ/wCZmf8wKHL/JiFb/zAocv8wKHL/Rjql/0Y6pf9GOqX/OjGJ/wCZmf9GOqX/Rjql/0Y6"
            + "pf+WX0H/ll9B/5ZfQf+WX0H/lm9b/6p9Zv+Wb1v/lm9b/4dVO/+WX0H/ll9B/5ZfQf+qfWb/lm9b"
            + "/6p9Zv+Wb1v/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    private static Skin listSkin() {
        byte[] data = java.util.Base64.getDecoder().decode(STEVE_SKIN_B64);
        return new Skin(data, "Standard_Custom");
    }

    /** 把 Java 玩家镜像加进基岩端玩家列表（暂停菜单/玩家列表可见） */
    private static PlayerListPacket buildPlayerListAdd(Virtual v) {
        PlayerListPacket pk = new PlayerListPacket();
        pk.type = PlayerListPacket.TYPE_ADD;
        pk.entries = new PlayerListPacket.Entry[]{
                new PlayerListPacket.Entry(v.uuid, v.eid, v.name, listSkin())
        };
        return pk;
    }

    /** 一次挂全部 Java 玩家镜像的列表项（玩家进服/切维度补发用） */
    private PlayerListPacket buildPlayerListAddAll() {
        Virtual[] vs = remotePlayers.values().toArray(new Virtual[0]);
        PlayerListPacket pk = new PlayerListPacket();
        pk.type = PlayerListPacket.TYPE_ADD;
        pk.entries = new PlayerListPacket.Entry[vs.length];
        for (int i = 0; i < vs.length; i++) {
            pk.entries[i] = new PlayerListPacket.Entry(vs[i].uuid, vs[i].eid, vs[i].name, listSkin());
        }
        return pk;
    }

    private static PlayerListPacket buildPlayerListRemove(java.util.UUID uuid) {
        PlayerListPacket pk = new PlayerListPacket();
        pk.type = PlayerListPacket.TYPE_REMOVE;
        pk.entries = new PlayerListPacket.Entry[]{ new PlayerListPacket.Entry(uuid) };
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

    /**
     * 真实实体被 Java 位置驱动后，显式向同维度玩家广播移动包。
     * Nukkit 0.14 的 Entity.teleport 不保证向客户端广播实体移动，
     * 不补发的话基岩端看到的生物永远停在生成点。
     */
    private void broadcastMoveReal(Entity real, double x, double y, double z, float yaw, float pitch, int dim) {
        MoveEntityPacket pk = new MoveEntityPacket();
        pk.entities = new MoveEntityPacket.Entry[]{
                new MoveEntityPacket.Entry(real.getId(), x, y, z, yaw, yaw, pitch)
        };
        broadcast(pk, dim);
    }

    /** dim=-1 广播给所有玩家（如移除包）；否则只发给同维度玩家（跨维度实体不可见） */
    private void broadcast(DataPacket pk, int dim) {
        for (Player p : Server.getInstance().getOnlinePlayers().values()) {
            if (dim >= 0 && dimOf(p.getLevel()) != dim) continue;
            p.dataPacket(pk);
        }
    }

    private void broadcastRemovePlayer(Virtual v) {
        RemovePlayerPacket pk = new RemovePlayerPacket();
        pk.eid = v.eid;
        pk.uuid = v.uuid;
        broadcast(pk, -1);
    }

    /** 跨维度查找实体（0.14.3 的 Level.getEntity 只查本维度） */
    private static Entity findEntityByEid(long eid) {
        for (Level lv : Server.getInstance().getLevels().values()) {
            Entity ent = lv.getEntity(eid);
            if (ent != null) return ent;
        }
        return null;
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

