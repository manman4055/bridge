package net.bridge.javaside;

import com.google.gson.JsonObject;
import net.bridge.sync.BedrockChunkCodec;
import net.bridge.sync.IdMapper;
import net.bridge.sync.SyncLink;
import net.bridge.sync.SyncMessage;
import net.minecraft.server.v1_14_R1.Entity;
import net.minecraft.server.v1_14_R1.EntityHuman;
import net.minecraft.server.v1_14_R1.EntityPlayer;
import net.minecraft.server.v1_14_R1.IBlockData;
import net.minecraft.server.v1_14_R1.MinecraftServer;
import net.minecraft.server.v1_14_R1.Packet;
import net.minecraft.server.v1_14_R1.PacketPlayOutEntityDestroy;
import net.minecraft.server.v1_14_R1.PacketPlayOutEntityTeleport;
import net.minecraft.server.v1_14_R1.PacketPlayOutNamedEntitySpawn;
import net.minecraft.server.v1_14_R1.PacketPlayOutPlayerInfo;
import net.minecraft.server.v1_14_R1.PacketPlayInUseEntity;
import net.minecraft.server.v1_14_R1.PlayerInteractManager;
import net.minecraft.server.v1_14_R1.WorldServer;
import com.mojang.authlib.GameProfile;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.v1_14_R1.entity.CraftPlayer;
import org.bukkit.craftbukkit.v1_14_R1.CraftWorld;
import org.bukkit.craftbukkit.v1_14_R1.block.data.CraftBlockData;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Paper 1.14.4 侧服务端互通插件。
 * 直连 Nukkit 0.14.3 侧 BridgeSync 插件，双向同步玩家实体、生物实体、方块与聊天。
 * 对端玩家以 NMS 虚拟玩家实体注入 Java 世界，不依赖 mineflayer 或任何假客户端。
 */
public final class JavaBridge extends JavaPlugin implements Listener {

    private static final AtomicLong EID = new AtomicLong(300000);

    private IdMapper mapper;
    private SyncLink link;
    private String mode = "server";
    private String host = "127.0.0.1";
    private int port = 25566;
    private String worldAuthority = "java";
    private int syncRadius = 3;
    private boolean suppressBlockEvents = false;

    /** 对端玩家 id -> NMS 虚拟玩家 */
    private final Map<String, EntityPlayer> remotePlayers = new LinkedHashMap<>();
    /** 对端玩家 id -> 所在维度（0=主世界, 1=下界） */
    private final Map<String, Integer> remotePlayerDims = new HashMap<>();
    /** 对端生物 key -> Bukkit 实体 */
    private final Map<String, org.bukkit.entity.Entity> remoteEntities = new LinkedHashMap<>();
    /** 对端生物 key -> 所在维度 */
    private final Map<String, Integer> remoteEntityDims = new HashMap<>();
    /** 本地玩家上次广播位置 */
    private final Map<String, double[]> lastPlayerMove = new HashMap<>();
    /** 本地玩家上次广播维度 */
    private final Map<String, Integer> lastPlayerDim = new HashMap<>();
    /** 本地生物上次广播位置 */
    private final Map<Long, double[]> lastEntityMove = new HashMap<>();
    /** 上一次扫描到的本地生物 key */
    private final Set<String> knownLocalEntities = new HashSet<>();
    /** 已推送过的区块（"dim:cx,cz"），按需同步用 */
    private final Set<String> pushedChunks = new HashSet<>();
    /** 两座传送门的落点（主世界/下界），供 DIM_SYNC 时重发方块 */
    private final Map<Integer, int[]> portalAnchors = new HashMap<>();

    // ====================== 末地（真实末地维度，按需加载） ======================
    /** 玩家进末地门时记录的入口坐标（回程用） */
    private final Map<String, double[]> endReturnPoints = new HashMap<>();
    /** 末地门冷却（毫秒时间戳），防来回抖动 */
    private final Map<String, Long> endCooldowns = new HashMap<>();
    /** 末地按需加载：最近一次使用时间戳（毫秒） */
    private volatile long endLastUse = 0;

    /** 按需加载末地世界：未加载则创建（真实 THE_END 环境，主岛+末影人），并建回程门 */
    private World ensureEndWorld() {
        World ew = worldOf(2);
        if (ew != null) {
            endLastUse = System.currentTimeMillis();
            return ew;
        }
        ew = new org.bukkit.WorldCreator("world_the_end").environment(World.Environment.THE_END).createWorld();
        if (ew == null) return null;
        getLogger().info("末地世界按需加载完成（玩家进末地门触发）");
        // 原版末影龙 0.14 客户端没有贴图，移除真龙，用命名末影人代替
        for (org.bukkit.entity.Entity e : ew.getEntities()) {
            if (e instanceof org.bukkit.entity.EnderDragon) e.remove();
        }
        buildEndReturnPortal(ew);
        endLastUse = System.currentTimeMillis();
        return ew;
    }

    /** 无人使用末地时卸载（保存），释放内存 */
    private void unloadEndIfIdle() {
        World ew = worldOf(2);
        if (ew == null) return;
        for (Integer d : remotePlayerDims.values()) {
            if (d != null && d == 2) return;
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getWorld().getEnvironment() == World.Environment.THE_END) return;
        }
        if (System.currentTimeMillis() - endLastUse < NETHER_IDLE_UNLOAD_MS) return;
        if (Bukkit.unloadWorld(ew, true)) {
            getLogger().info("末地世界已按需卸载（无人使用，已保存）");
        }
    }

    /** 末地安全落点：主岛中心附近螺旋找一块实心地面（避开 (0,0) 出口传送门基座） */
    private static int[] endSpawnGround(World w) {
        for (int r = 0; r < 24; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    int y = w.getHighestBlockYAt(dx, dz);
                    if (y > 1 && w.getBlockAt(dx, y, dz).getType().isSolid()
                            && w.getBlockAt(dx, y + 1, dz).getType() == Material.AIR) {
                        return new int[]{dx, y + 1, dz};
                    }
                }
            }
        }
        return new int[]{0, w.getHighestBlockYAt(0, 0) + 1, 0};
    }

    /** 在末地主岛出生点旁建回程门环（对应原版出口传送门）+ 生成末影龙（末影人代替） */
    private void buildEndReturnPortal(World ew) {
        try {
            int[] g = endSpawnGround(ew);
            int rx = g[0] + 6, rz = g[2] + 6;
            int ry = ew.getHighestBlockYAt(rx, rz) + 1;
            suppressBlockEvents = true;
            try {
                // 5×5 末地石基座，防止门环悬空
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        setPortalBlock(ew, rx + dx, ry - 1, rz + dz, Material.END_STONE, 2);
                    }
                }
            } finally {
                suppressBlockEvents = false;
            }
            buildEndRing(ew, rx, ry, rz, 2);
            portalAnchors.put(2, new int[]{rx, ry, rz});
            spawnArenaDragon(ew, g[0], g[1], g[2]);
            getLogger().info("末地回程门已就绪: (" + rx + "," + ry + "," + rz + ")");
        } catch (Exception e) {
            getLogger().warning("建末地回程门失败: " + e.getMessage());
        }
    }

    @Override
    public void onEnable() {
        loadConfig();
        try {
            mapper = new IdMapper();
        } catch (Exception e) {
            getLogger().severe("加载映射表失败: " + e.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        link = new SyncLink(mode, host, port, "java", this::onSyncMessage);
        link.start();
        new BukkitRunnable() {
            @Override public void run() { tick(); }
        }.runTaskTimer(this, 10, 5);
        // 下界/末地按需卸载：每 10 秒检查一次，无人使用 5 分钟后卸载（保存）
        Bukkit.getScheduler().runTaskTimer(this, this::unloadNetherIfIdle, 200L, 200L);
        Bukkit.getScheduler().runTaskTimer(this, this::unloadEndIfIdle, 300L, 200L);
        // 服务器世界加载完成后：在主世界出生点与下界对应位置各建一座传送门
        Bukkit.getScheduler().runTaskLater(this, this::buildPortals, 100L);
        getLogger().info("BridgeSync 已启用: mode=" + mode + " target=" + host + ":" + port
                + " authority=" + worldAuthority + " states=" + mapper.stateCount());
    }

    @Override
    public void onDisable() {
        if (link != null) link.stop();
    }

    /** 测试命令：模拟 Java 玩家加入/退出，验证基岩端能否看到 Java 玩家镜像 */
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length < 1) return false;
        String name = args[0];
        if (command.getName().equalsIgnoreCase("bsfakejoin")) {
            Location s = Bukkit.getWorlds().get(0).getSpawnLocation();
            send(SyncMessage.playerJoin("fake:" + name, name, s.getX(), s.getY(), s.getZ(), 0f, 0f, 20f));
            sender.sendMessage("[BridgeSync] 已发送假加入: " + name);
            return true;
        }
        if (command.getName().equalsIgnoreCase("bsfakequit")) {
            send(SyncMessage.playerQuit("fake:" + name));
            sender.sendMessage("[BridgeSync] 已发送假退出: " + name);
            return true;
        }
        return false;
    }

    private void loadConfig() {
        try {
            File dir = getDataFolder();
            if (!dir.exists()) dir.mkdirs();
            File cfg = new File(dir, "config.yml");
            if (!cfg.exists()) {
                String def = "# Paper 1.14.4 <-> Nukkit 0.14.3 服务端直连同步\n"
                        + "mode: server            # server=等待对端连入, client=主动连对端\n"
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
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        injectPvpInterceptor(p);
        send(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ(),
                p.getLocation().getYaw(), p.getLocation().getPitch(), (float) p.getHealth()));
        // 给新加入的 Java 玩家补发同维度的 Bedrock 虚拟玩家
        int dim = dimOf(p.getWorld());
        for (Map.Entry<String, EntityPlayer> en : remotePlayers.entrySet()) {
            if (remotePlayerDims.getOrDefault(en.getKey(), 0) == dim) {
                spawnVirtualPlayerTo(en.getValue(), p);
            }
        }
        for (org.bukkit.entity.Entity v : remoteEntities.values()) {
            // Bukkit 原生实体已由世界自动同步给新玩家
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        lastPlayerMove.remove(p.getUniqueId().toString());
        send(SyncMessage.playerQuit(p.getUniqueId().toString()));
    }

    // ====================== 跨端 PVP（Java → Bedrock）======================

    /**
     * 向玩家网络管道注入攻击拦截器：镜像基岩玩家不是世界内实体，原版攻击路径
     * 找不到目标会静默忽略。这里在 packet_handler 之前截获 PacketPlayInUseEntity，
     * 目标是镜像且动作是 ATTACK 时取消原包并把伤害转发给基岩端。
     */
    private void injectPvpInterceptor(Player p) {
        try {
            Object conn = ((CraftPlayer) p).getHandle().playerConnection;
            java.lang.reflect.Field nmf = conn.getClass().getField("networkManager");
            Object nm = nmf.get(conn);
            java.lang.reflect.Field chf = nm.getClass().getField("channel");
            io.netty.channel.Channel ch = (io.netty.channel.Channel) chf.get(nm);
            if (ch.pipeline().get("bridgepvp") != null) return;
            ch.pipeline().addBefore("packet_handler", "bridgepvp",
                    new io.netty.channel.ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(io.netty.channel.ChannelHandlerContext ctx, Object msg) throws Exception {
                            if (msg instanceof PacketPlayInUseEntity && handleMirrorAttack(p, (PacketPlayInUseEntity) msg)) {
                                return; // 已转发伤害，丢弃原包
                            }
                            super.channelRead(ctx, msg);
                        }
                    });
        } catch (Throwable t) {
            getLogger().warning("PVP 拦截器注入失败 " + p.getName() + ": " + t);
        }
    }

    /** 目标是镜像且为攻击时转发伤害并返回 true；否则返回 false 放行原包 */
    private boolean handleMirrorAttack(Player damager, PacketPlayInUseEntity pk) {
        try {
            java.lang.reflect.Field af = PacketPlayInUseEntity.class.getDeclaredField("action");
            af.setAccessible(true);
            Object action = af.get(pk);
            if (action != PacketPlayInUseEntity.EnumEntityUseAction.ATTACK) return false;
            int eid = pk.getEntityId();
            String bedrockId = null;
            for (Map.Entry<String, EntityPlayer> en : remotePlayers.entrySet()) {
                if (en.getValue().getId() == eid) {
                    bedrockId = en.getKey();
                    break;
                }
            }
            if (bedrockId == null) return false;
            float dmg = attackDamageOf(damager.getInventory().getItemInMainHand());
            send(SyncMessage.damage(bedrockId, damager.getUniqueId().toString(), dmg));
            getLogger().info("[BridgeSync] PVP " + damager.getName() + " -> Bedrock:" + bedrockId
                    + " dmg=" + dmg);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 简化攻击伤害：剑 4~7、工具 2、空手 1（与基岩端 attackDamageOf 同口径） */
    private static float attackDamageOf(org.bukkit.inventory.ItemStack held) {
        if (held == null) return 1.0f;
        switch (held.getType()) {
            case WOODEN_SWORD: case GOLDEN_SWORD: return 4.0f;
            case STONE_SWORD: return 5.0f;
            case IRON_SWORD: return 6.0f;
            case DIAMOND_SWORD: return 7.0f;
            default:
                if (held.getType().name().endsWith("_AXE") || held.getType().name().endsWith("_PICKAXE")
                        || held.getType().name().endsWith("_SHOVEL") || held.getType().name().endsWith("_HOE")) {
                    return 2.0f;
                }
                return 1.0f;
        }
    }

    @EventHandler
    public void onChat(AsyncPlayerChatEvent e) {
        send(SyncMessage.chat(e.getPlayer().getName(), e.getMessage()));
    }

    /** Java 玩家死亡 → 死亡消息同步给基岩端（本端由 Paper 原生广播） */
    @EventHandler
    public void onPlayerDeath(org.bukkit.event.entity.PlayerDeathEvent e) {
        try {
            String text = e.getDeathMessage() != null ? e.getDeathMessage() : e.getEntity().getName() + " died";
            send(SyncMessage.death(text));
        } catch (Exception ignored) {}
    }

    // ====================== 管理员指令（与基岩端同一开关与密码） ======================

    /** 管理员指令开关与密码（由基岩端经链路同步） */
    private volatile boolean adminEnabled = false;
    private volatile String adminPassword = "";

    @EventHandler
    public void onPlayerCommand(org.bukkit.event.player.PlayerCommandPreprocessEvent e) {
        String msg = e.getMessage().trim();
        if (!msg.startsWith("/")) return;
        String[] parts = msg.substring(1).split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) return;
        String cmd = parts[0].toLowerCase();

        if (cmd.equals("admin")) {
            e.setCancelled(true);
            Player p = e.getPlayer();
            if (!adminEnabled) {
                p.sendMessage("§c管理员功能未开启（基岩端 config.yml 里 admin-enabled 改为 true 并重启）");
                return;
            }
            if (parts.length < 2 || !parts[1].equals(adminPassword)) {
                p.sendMessage("§c密码错误");
                getLogger().warning(p.getName() + " 尝试 /admin 密码失败");
                return;
            }
            p.setOp(true);
            p.sendMessage("§a密码正确，你已成为管理员，可用 /tp /gamemode /setblock /fill /give /ban");
            getLogger().info(p.getName() + " 通过 /admin 升级为管理员");
            return;
        }

        // /tp <玩家名>：基岩玩家不在 Bukkit 玩家列表里（是虚拟镜像），原版命令找不到，
        // 这里补一条跨端找人传送通道；其余 /tp（坐标、真实玩家）交给原版处理
        if (cmd.equals("tp") && parts.length == 2 && e.getPlayer().isOp()) {
            String name = parts[1];
            if (Bukkit.getPlayerExact(name) != null) return;
            String mirrorId = null;
            EntityPlayer mirror = null;
            for (Map.Entry<String, EntityPlayer> en : remotePlayers.entrySet()) {
                if (en.getValue().getName() != null && en.getValue().getName().equalsIgnoreCase(name)) {
                    mirrorId = en.getKey();
                    mirror = en.getValue();
                    break;
                }
            }
            if (mirror == null) return;
            e.setCancelled(true);
            Player p = e.getPlayer();
            int dim = remotePlayerDims.getOrDefault(mirrorId, 0);
            World w = worldOf(dim);
            if (w == null) { p.sendMessage("§c目标所在维度未加载"); return; }
            p.teleport(new Location(w, mirror.locX, mirror.locY, mirror.locZ, p.getLocation().getYaw(),
                    p.getLocation().getPitch()));
            p.sendMessage("§a已传送到 " + mirror.getName());
            getLogger().info(p.getName() + " 跨端传送到基岩玩家 " + mirror.getName() + " dim=" + dim);
        }
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent e) {
        // 跨维度传送（下界门/指令等）→ 通知 Nukkit 刷新该玩家镜像的维度
        if (e.getTo() == null || e.getFrom() == null) return;
        int from = dimOf(e.getFrom().getWorld());
        int to = dimOf(e.getTo().getWorld());
        if (from == to) return;
        Player p = e.getPlayer();
        lastPlayerDim.put(p.getUniqueId().toString(), to);
        send(SyncMessage.playerDim(p.getUniqueId().toString(), to));
        getLogger().info(p.getName() + " 切换维度 -> " + (to == 1 ? "下界" : "主世界"));
    }

    // ====================== 传送门泛滥治理（2026-12-30 用户报告"地狱门多到离谱"）======================
    // 根因：原版过门逻辑每次穿越都会在落点自动建新门（PortalCreateEvent），
    // JavaBot/真实 Java 玩家反复过门，几天下来两个世界门泛滥成灾。
    // 治理：① 拦截一切原版建门；② 接管过门传送（走桥自己的锚点，不触发原版建门）；
    //      ③ 启动/下界加载时清理锚点附近的原版残留门。

    /** 原版建门一律取消（桥自己建门走 setType，不触发此事件，无冲突） */
    @EventHandler
    public void onPortalCreate(PortalCreateEvent e) {
        e.setCancelled(true);
        getLogger().info("已拦截原版建门 (" + e.getWorld().getName() + ")，防止传送门泛滥");
    }

    /** 接管原版过门：取消原版传送与建门，改走桥的锚点传送（与基岩端同一套落点） */
    @EventHandler
    public void onPlayerPortal(PlayerPortalEvent e) {
        e.setCancelled(true);
        Player p = e.getPlayer();
        int from = dimOf(e.getFrom().getWorld());
        int targetDim = from == 0 ? 1 : 0;
        World w = targetDim == 1 ? ensureNetherWorld() : Bukkit.getWorlds().get(0);
        if (w == null) return;
        int[] anchor = portalAnchors.get(targetDim);
        double tx, ty, tz;
        if (anchor != null) {
            tx = anchor[0] + 0.5; ty = anchor[1]; tz = anchor[2] + 0.5;
        } else {
            Location s = w.getSpawnLocation();
            tx = s.getX(); ty = s.getY(); tz = s.getZ();
        }
        if (targetDim == 1) {
            int[] safe = netherSafeSpot(w, (int) tx, (int) tz);
            tx = safe[0] + 0.5; ty = safe[1]; tz = safe[2] + 0.5;
        }
        p.teleport(new Location(w, tx, ty, tz, 0f, 0f));
        getLogger().info("接管过门: " + p.getName() + " dim" + from + "->" + targetDim
                + " (" + (int) tx + "," + (int) ty + "," + (int) tz + ")");
    }

    /** 重生安全落点：重生后若脚/头埋进实体方块，就近挪到净空位置（2026-12-30 用户报告"重生在方块里"） */
    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent e) {
        final Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            World w = p.getWorld();
            int fx = p.getLocation().getBlockX(), fz = p.getLocation().getBlockZ(), fy = p.getLocation().getBlockY();
            boolean feetSolid = w.getBlockAt(fx, fy, fz).getType().isSolid();
            boolean headSolid = w.getBlockAt(fx, fy + 1, fz).getType().isSolid();
            if (!feetSolid && !headSolid) return;
            // 螺旋找 2×2 足印全净空的落点（复用下界落点搜索，含支撑检查）
            for (int r = 0; r <= 6; r++) {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                        int y = footprintGroundY(w, fx + dx, fz + dz);
                        if (y > 0) {
                            p.teleport(new Location(w, fx + dx + 0.5, y, fz + dz + 0.5,
                                    p.getLocation().getYaw(), p.getLocation().getPitch()));
                            getLogger().info("重生落点被埋 (" + fx + "," + fy + "," + fz
                                    + ")，已挪到 (" + (fx + dx) + "," + y + "," + (fz + dz) + ")");
                            return;
                        }
                    }
                }
            }
            // 兜底：地表最高点 +1
            int top = w.getHighestBlockYAt(fx, fz) + 1;
            p.teleport(new Location(w, fx + 0.5, top, fz + 0.5, p.getLocation().getYaw(), p.getLocation().getPitch()));
            getLogger().info("重生落点被埋 (" + fx + "," + fy + "," + fz + ")，已挪到地表 y=" + top);
        }, 2L);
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
        // 挖掉方块：事件里的 b 是被挖前的方块，必须发空气（state=0）
        int state = "break".equals(action) ? 0 : stateId(b);
        send(SyncMessage.withDim(SyncMessage.blockChange(b.getX(), b.getY(), b.getZ(), state, "java:" + action),
                dimOf(b.getWorld())));
        // Java 玩家放置了新版本方块：登记名字，基岩玩家挖掉时掉命名物品
        if (!"break".equals(action) && mapper.isUnknownState(state)) {
            send(SyncMessage.withDim(SyncMessage.unkBlock(b.getX(), b.getY(), b.getZ(), mapper.unknownName(state)),
                    dimOf(b.getWorld())));
        }
    }

    /** 0=主世界, 1=下界, 2=末地 */
    private static int dimOf(World w) {
        if (w == null) return 0;
        if (w.getEnvironment() == World.Environment.NETHER) return 1;
        if (w.getEnvironment() == World.Environment.THE_END) return 2;
        return 0;
    }

    private static World worldOf(int dim) {
        if (dim == 1) {
            for (World w : Bukkit.getWorlds()) {
                if (w.getEnvironment() == World.Environment.NETHER) return w;
            }
            return null;
        }
        if (dim == 2) {
            for (World w : Bukkit.getWorlds()) {
                if (w.getEnvironment() == World.Environment.THE_END) return w;
            }
            return null;
        }
        return Bukkit.getWorlds().get(0);
    }

    /** 生物密度上限：附近同类型生物达到该数量时不再经桥接生成（2026-12-26 冒猪事件） */
    private static final int MOB_DENSITY_CAP = 15;
    /** 密度统计半径（格） */
    private static final double MOB_DENSITY_RADIUS = 16.0;

    /** 统计某维度世界中以 (x,y,z) 为中心、半径 MOB_DENSITY_RADIUS 内的同类型生物数量 */
    private static int nearbyMobCount(World w, org.bukkit.entity.EntityType type, double x, double y, double z) {
        int n = 0;
        double r2 = MOB_DENSITY_RADIUS * MOB_DENSITY_RADIUS;
        for (org.bukkit.entity.Entity e : w.getEntities()) {
            if (e.getType() != type) continue;
            Location l = e.getLocation();
            double dx = l.getX() - x, dy = l.getY() - y, dz = l.getZ() - z;
            if (dx * dx + dy * dy + dz * dz <= r2) n++;
        }
        return n;
    }

    // ====================== 传送门 ======================

    /** 在主世界出生点旁与下界对应位置（÷8 坐标）各建一座黑曜石传送门 */
    private void buildPortals() {
        try {
            World ow = Bukkit.getWorlds().get(0);
            Location s = ow.getSpawnLocation();
            int px = s.getBlockX() + 3, pz = s.getBlockZ() + 3;
            int py = ow.getHighestBlockYAt(px, pz) + 1;
            getLogger().info("建门扫描: px=" + px + " pz=" + pz + " highest+1=" + py);
            // 基岩 0.14 世界高度 128：门必须建在基岩端可达高度。
            if (py > 120) py = 120;
            // 2026-12-30 根因修复：getHighestBlockYAt 返回的是最高方块上一格的空位，
            // 再 +1 后起点悬在门顶上方一格的空气里——旧扫描脚下碰到空气就断，
            // 永远穿不到门框，每重启照爬 5 格（实测 87→92）。
            // 现在空气与旧门框（黑曜石/门方块）一起向下穿，落到第一块非门框实心地面上；
            // 最低一块门框黑曜石是当年替换掉的地表，其上一格才是原门锚点，回抬 1。
            boolean skippedFrame = false;
            while (py > 1) {
                Material below = ow.getBlockAt(px, py - 1, pz).getType();
                if (below == Material.AIR || below == Material.OBSIDIAN || below == Material.NETHER_PORTAL) {
                    if (below != Material.AIR) skippedFrame = true;
                    py--;
                } else break;
            }
            if (skippedFrame) py++;
            getLogger().info("建门锚点: " + px + "," + py + "," + pz);
            buildPortal(ow, px, py, pz, 0);
            portalAnchors.put(0, new int[]{px, py, pz});
            // 启动 5 秒后清理主世界锚点附近的历史残留门（等区块加载完）
            final World fow = ow;
            Bukkit.getScheduler().runTaskLater(this, () -> cleanupStrayPortals(fow, 0), 100L);
            World ne = worldOf(1);
            if (ne == null) {
                getLogger().warning("下界未加载（按需加载，玩家踩门时才建）");
                return;
            }
            buildNetherPortal(ne);
            cleanupStrayPortals(ne, 1);
            getLogger().info("传送门已就绪: 主世界(" + px + ") / 下界");
        } catch (Exception e) {
            getLogger().warning("建传送门失败: " + e.getMessage());
        }
    }

    /** 在下界世界出生点对应位置建传送门并记录锚点 */
    private void buildNetherPortal(World ne) {
        Location s = Bukkit.getWorlds().get(0).getSpawnLocation();
        int nx = s.getBlockX() / 8, nz = s.getBlockZ() / 8;
        int ny = netherGroundY(ne, nx, nz);
        buildPortal(ne, nx, ny, nz, 1);
        portalAnchors.put(1, new int[]{nx, ny, nz});
    }

    /** 下界按需加载：最近一次使用时间戳（毫秒），0=从未使用 */
    private volatile long netherLastUse = 0;
    /** 下界无人使用多久后卸载 */
    private static final long NETHER_IDLE_UNLOAD_MS = 5 * 60 * 1000L;

    /** 按需加载下界世界：未加载则从 world_nether 文件夹加载并补建传送门 */
    private World ensureNetherWorld() {
        World ne = worldOf(1);
        if (ne != null) {
            netherLastUse = System.currentTimeMillis();
            return ne;
        }
        ne = new org.bukkit.WorldCreator("world_nether").environment(World.Environment.NETHER).createWorld();
        if (ne == null) return null;
        getLogger().info("下界世界按需加载完成（玩家进传送门触发）");
        // 下界卸载期间 pushedChunks 仍保留上次会话的 dim=1 记录，重新加载后
        // 补推请求会被去重跳过，客户端收不到下界地形（2026-12-31 用户报告）。
        // 清掉 dim=1 的记录，让下界区块按当前会话重新推送
        pushedChunks.removeIf(k -> k.startsWith("1:"));
        buildNetherPortal(ne);
        cleanupStrayPortals(ne, 1);
        netherLastUse = System.currentTimeMillis();
        return ne;
    }

    /** 无人使用下界时卸载（保存），释放内存 */
    private void unloadNetherIfIdle() {
        World ne = worldOf(1);
        if (ne == null) return;
        for (Integer d : remotePlayerDims.values()) {
            if (d != null && d == 1) return;
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getWorld().getEnvironment() == World.Environment.NETHER) return;
        }
        if (System.currentTimeMillis() - netherLastUse < NETHER_IDLE_UNLOAD_MS) return;
        if (Bukkit.unloadWorld(ne, true)) {
            getLogger().info("下界世界已按需卸载（无人使用，已保存）");
        }
    }

    /** 下界安全落点：从 y=33 起向上找第一块实心方块，且上方两格净空（防头部埋墙窒息）。
     *  2026-12-30：与主世界锚点同款修复——空气与旧门框（黑曜石/门方块）一起向下穿，
     *  最低一块门框的上面一格即原门锚点（回抬 1），防止每次重启爬高。 */
    private static int netherGroundY(World w, int x, int z) {
        for (int y = 33; y < 126; y++) {
            if (w.getBlockAt(x, y, z).getType().isSolid()
                    && !w.getBlockAt(x, y + 1, z).getType().isSolid()
                    && !w.getBlockAt(x, y + 2, z).getType().isSolid()) {
                int py = y + 1;
                boolean skippedFrame = false;
                while (py > 1) {
                    Material below = w.getBlockAt(x, py - 1, z).getType();
                    if (below == Material.AIR || below == Material.OBSIDIAN || below == Material.NETHER_PORTAL) {
                        if (below != Material.AIR) skippedFrame = true;
                        py--;
                    } else break;
                }
                if (skippedFrame) py++;
                return py;
            }
        }
        return 64;
    }

    /** 下界传送落点：在 (bx,bz) 附近按距离螺旋搜索一个 2×2 足印全净空
     *  （脚 y 与头 y+1 四列全空气、至少一列 y-1 实心作支撑）、且不与下界门
     *  重叠的位置；找不到退回原坐标 y=64。返回 {x, y, z}。 */
    private int[] netherSafeSpot(World w, int bx, int bz) {
        int[] anchor = portalAnchors.get(1);
        for (int r = 0; r <= 8; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    int cx = bx + dx, cz = bz + dz;
                    // 避开下界门（锚点 x±3、z±1 范围），防止落进门里来回弹
                    if (anchor != null && Math.abs(cx - anchor[0]) <= 3 && Math.abs(cz - anchor[2]) <= 1) continue;
                    int y = footprintGroundY(w, cx, cz);
                    if (y > 0) return new int[]{cx, y, cz};
                }
            }
        }
        return new int[]{bx, 64, bz};
    }

    /** 2×2 足印四列在 y、y+1 全空气且四列 y-1 全实心，返回 y；不安全返回 0。
     *  2026-12-30 修复：原来只要求「至少一列」y-1 实心，玩家落点自身列下方可能是
     *  十几格深的空洞（旁边堡垒墙给了假支撑），进门就往下掉——必须四列全实心。 */
    private static int footprintGroundY(World w, int x, int z) {
        int[][] cols = {{x, z}, {x + 1, z}, {x, z + 1}, {x + 1, z + 1}};
        for (int y = 33; y < 126; y++) {
            boolean ok = true;
            for (int[] c : cols) {
                if (w.getBlockAt(c[0], y, c[1]).getType().isSolid()
                        || w.getBlockAt(c[0], y + 1, c[1]).getType().isSolid()
                        || !w.getBlockAt(c[0], y - 1, c[1]).getType().isSolid()) { ok = false; break; }
            }
            if (ok) return y;
        }
        return 0;
    }

    // ====================== 末地传送门 ======================

    /** 末地门内环材质：0.14 客户端没有黑色末地门方块，用黑色羊毛代替（黑色平面，视觉最接近） */
    private static final Material END_FLOOR_MAT = Material.BLACK_WOOL;

    /** 建末地传送门环：12 个框架方块围 3×3 内环，内环填黑色羊毛 */
    private void buildEndRing(World w, int x, int y, int z, int dim) {
        suppressBlockEvents = true;
        try {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    int cheb = Math.max(Math.abs(dx), Math.abs(dz));
                    if (cheb < 2) {
                        setPortalBlock(w, x + dx, y, z + dz, END_FLOOR_MAT, dim);
                    } else if (!(Math.abs(dx) == 2 && Math.abs(dz) == 2)) {
                        // 四角不放框架（5×5 减四角 = 12 框架）
                        setPortalBlock(w, x + dx, y, z + dz, Material.END_PORTAL_FRAME, dim);
                    }
                }
            }
        } finally {
            suppressBlockEvents = false;
        }
    }

    /** 检查玩家脚部 (fx,fy,fz) 是否位于完整原版末地门环的内环 3×3 内：
     *  框架与脚同层（内环空气，玩家自建门）或框架在脚下一层（内环羊毛/实心，回程门）。 */
    private static boolean isEndRingAt(World w, int fx, int fy, int fz) {
        if (fy <= 0) return false;
        for (int cy = fy; cy >= fy - 1; cy--) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (isEndRingCenter(w, fx + dx, cy, fz + dz)) return true;
                }
            }
        }
        return false;
    }

    private static boolean isEndRingCenter(World w, int cx, int cy, int cz) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int cheb = Math.max(Math.abs(dx), Math.abs(dz));
                if (cheb != 2) continue;
                if (Math.abs(dx) == 2 && Math.abs(dz) == 2) continue;
                if (w.getBlockAt(cx + dx, cy, cz + dz).getType() != Material.END_PORTAL_FRAME) return false;
            }
        }
        return true;
    }

    /** 末影龙：0.14 没有末影龙贴图，用命名末影人代替 */
    private void spawnArenaDragon(World w, double x, double y, double z) {
        for (org.bukkit.entity.Entity e : w.getNearbyEntities(new Location(w, x, y, z), 12, 12, 12)) {
            if (e instanceof org.bukkit.entity.Enderman
                    && e.getCustomName() != null && e.getCustomName().contains("末影龙")) {
                return; // 已有，不重复生成
            }
        }
        org.bukkit.entity.Enderman dr = (org.bukkit.entity.Enderman)
                w.spawnEntity(new Location(w, x + 3, y, z - 3), org.bukkit.entity.EntityType.ENDERMAN);
        dr.setCustomName("§5末影龙");
        dr.setCustomNameVisible(true);
        dr.setRemoveWhenFarAway(false);
    }

    private void buildPortal(World w, int x, int y, int z, int dim) {
        suppressBlockEvents = true;
        try {
            for (int dx = 0; dx < 4; dx++) {
                for (int dy = -1; dy <= 4; dy++) {
                    boolean frame = dx == 0 || dx == 3 || dy == -1 || dy == 4;
                    boolean portal = !frame && dy <= 3 && dy >= 0 && dx >= 1 && dx <= 2;
                    if (dy == -1) {
                        setPortalBlock(w, x + dx - 1, y - 1, z, Material.OBSIDIAN, dim);
                        setPortalBlock(w, x + dx, y - 1, z, Material.OBSIDIAN, dim);
                    } else {
                        setPortalBlock(w, x + dx, y + dy, z,
                                frame ? Material.OBSIDIAN : Material.NETHER_PORTAL, dim);
                    }
                }
            }
        } finally {
            suppressBlockEvents = false;
        }
    }

    private void setPortalBlock(World w, int x, int y, int z, Material m, int dim) {
        Block b = w.getBlockAt(x, y, z);
        if (b.getType() == m) return;
        b.setType(m, false);
        int state = stateId(b);
        send(SyncMessage.withDim(SyncMessage.blockChange(x, y, z, state, "java:portal"), dim));
    }

    /** 清理锚点附近的原版残留传送门：扫描锚点周围 5×5 区块内的下界门方块，
     *  不属于锚点门本体（x+1..x+2, y..y+3, z）的一律拆除并同步基岩端。
     *  用于治理"地狱门多到离谱"：历史原版建门积累的残留。 */
    private void cleanupStrayPortals(World w, int dim) {
        int[] anchor = portalAnchors.get(dim);
        if (anchor == null) return;
        int removed = 0;
        int acx = anchor[0] >> 4, acz = anchor[2] >> 4;
        for (int dx = -5; dx <= 5; dx++) {
            for (int dz = -5; dz <= 5; dz++) {
                int cx = acx + dx, cz = acz + dz;
                if (!w.isChunkLoaded(cx, cz)) continue;
                for (int x = cx << 4; x < (cx << 4) + 16; x++) {
                    for (int z = cz << 4; z < (cz << 4) + 16; z++) {
                        for (int y = 0; y < 128; y++) {
                            if (w.getBlockAt(x, y, z).getType() != Material.NETHER_PORTAL) continue;
                            boolean own = x >= anchor[0] + 1 && x <= anchor[0] + 2
                                    && y >= anchor[1] && y <= anchor[1] + 3
                                    && z == anchor[2];
                            if (own) continue;
                            w.getBlockAt(x, y, z).setType(Material.AIR, false);
                            send(SyncMessage.withDim(SyncMessage.blockChange(x, y, z, 0, "java:portal-clean"), dim));
                            removed++;
                        }
                    }
                }
            }
        }
        if (removed > 0) getLogger().info("清理残留传送门 " + removed + " 格 (dim=" + dim + " 锚点 "
                + anchor[0] + "," + anchor[1] + "," + anchor[2] + ")");
    }

    @EventHandler
    public void onDamage(EntityDamageByEntityEvent e) {
        org.bukkit.entity.Entity victim = e.getEntity();
        String target = victim instanceof Player
                ? victim.getUniqueId().toString() : "java:" + victim.getEntityId();
        String by = e.getDamager() instanceof Player
                ? e.getDamager().getUniqueId().toString() : "java:" + e.getDamager().getEntityId();
        send(SyncMessage.damage(target, by, (float) e.getDamage()));
    }

    /**
     * 生物死亡掉落处理：
     * 1) 玩家亲手击杀末影人 → 额外掉末地门框架（收集框架摆原版形状激活末地门）；
     * 2) 非玩家击杀（窒息等环境死亡、对端同步死亡）→ 清空掉落：
     *    基岩玩家打死的生物在 Nukkit 端已有掉落，本端原体死亡再掉一份就成了
     *    "地上捡不起来的猪肉"；环境死亡的掉落物同步到基岩端同样捡不起来。
     */
    @EventHandler
    public void onEntityDeath(org.bukkit.event.entity.EntityDeathEvent e) {
        org.bukkit.event.entity.EntityDamageEvent cause = e.getEntity().getLastDamageCause();
        boolean byPlayer = cause instanceof EntityDamageByEntityEvent
                && ((EntityDamageByEntityEvent) cause).getDamager() instanceof Player;
        if (!byPlayer) {
            e.getDrops().clear();
        } else if (e.getEntity() instanceof org.bukkit.entity.Enderman) {
            e.getDrops().add(new org.bukkit.inventory.ItemStack(Material.END_PORTAL_FRAME, 1));
        }
    }

    private void tick() {
        if (link != null && link.isConnected()) {
            // 下界有人（基岩镜像或 Java 玩家）时刷新使用时间，防止按需卸载把下界拆了：
            // 卸载后基岩端丢区块 → 客户端无地形反复坠落 → 虚空守卫反复拉起 = 盘旋循环
            boolean netherInUse = false;
            for (Integer d : remotePlayerDims.values()) {
                if (d != null && d == 1) { netherInUse = true; break; }
            }
            if (!netherInUse) {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getWorld().getEnvironment() == World.Environment.NETHER) { netherInUse = true; break; }
                }
            }
            if (netherInUse) netherLastUse = System.currentTimeMillis();
            // 玩家位置（含维度）+ 走到新区块时按需推送地形
            for (Player p : Bukkit.getOnlinePlayers()) {
                Location l = p.getLocation();
                String id = p.getUniqueId().toString();
                int dim = dimOf(p.getWorld());
                double[] last = lastPlayerMove.get(id);
                Integer lastDim = lastPlayerDim.get(id);
                if (last == null || lastDim == null || lastDim != dim
                        || dist2(last, l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()) > 0.0025) {
                    lastPlayerMove.put(id, new double[]{l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()});
                    lastPlayerDim.put(id, dim);
                    send(SyncMessage.withDim(
                            SyncMessage.playerMove(id, l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()), dim));
                }
                queueChunksAround(dim, l.getBlockX() >> 4, l.getBlockZ() >> 4, 3);
                // 末地门检测（真实 Java 玩家）：身处原版形状门环（12 框架齐全）的内环 3×3 中触发
                if (isEndRingAt(p.getWorld(), l.getBlockX(), l.getBlockY(), l.getBlockZ())) {
                    long now = System.currentTimeMillis();
                    Long cd = endCooldowns.get(id);
                    if (cd == null || now > cd) {
                        endCooldowns.put(id, now + 5000);
                        boolean toEnd = dim == 0;
                        double tx, tz;
                        if (toEnd) {
                            endReturnPoints.put(id, new double[]{l.getX(), l.getZ()});
                        }
                        int targetDim = toEnd ? 2 : 0;
                        World tw = toEnd ? ensureEndWorld() : Bukkit.getWorlds().get(0);
                        if (tw != null) {
                            if (toEnd) {
                                int[] g = endSpawnGround(tw);
                                tx = g[0] + 0.5;
                                tz = g[2] + 0.5;
                            } else {
                                double[] ret = endReturnPoints.remove(id);
                                if (ret != null) {
                                    tx = Math.floor(ret[0]) + 3.5;
                                    tz = ret[1];
                                } else {
                                    Location sp = tw.getSpawnLocation();
                                    tx = sp.getX();
                                    tz = sp.getZ();
                                }
                            }
                            int ty = tw.getHighestBlockYAt((int) tx, (int) tz) + 1;
                            p.teleport(new Location(tw, tx, ty, tz, 0f, 0f));
                            getLogger().info(p.getName() + (toEnd ? " 进入末地传送门" : " 离开末地")
                                    + " -> " + (int) tx + "," + ty + "," + (int) tz);
                        }
                    }
                }
            }
            // Bedrock 镜像玩家走到哪里就把地形推到哪里
            for (Map.Entry<String, EntityPlayer> e : remotePlayers.entrySet()) {
                int dim = remotePlayerDims.getOrDefault(e.getKey(), 0);
                EntityPlayer ep = e.getValue();
                queueChunksAround(dim, ((int) Math.floor(ep.locX)) >> 4, ((int) Math.floor(ep.locZ)) >> 4, 3);
            }
            // 实体扫描（全部维度）；新实体每轮限额，避免世界加载时风暴挤死对端主线程
            int budget = 30;
            Set<String> now = new HashSet<>();
            for (World w : Bukkit.getWorlds()) {
                int dim = dimOf(w);
                for (org.bukkit.entity.Entity ent : w.getEntities()) {
                    if (ent instanceof Player || remoteEntities.containsValue(ent)) continue;
                    // 原版末影龙不同步（0.14 客户端无贴图），末地用命名末影人代替
                    if (ent instanceof org.bukkit.entity.EnderDragon) continue;
                    // 末影水晶同步过去会降级成猪贴图，不同步
                    if (ent.getType().name().toLowerCase().contains("crystal")) continue;
                    String key = "java:" + ent.getEntityId();
                    now.add(key);
                    boolean known = knownLocalEntities.contains(key);
                    if (!known) {
                        if (budget <= 0) continue; // 新实体留给后续轮次
                        budget--;
                        knownLocalEntities.add(key);
                    }
                    Location l = ent.getLocation();
                    double[] last = lastEntityMove.get((long) ent.getEntityId());
                    if (!known || last == null
                            || dist2(last, l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()) > 0.01) {
                        lastEntityMove.put((long) ent.getEntityId(),
                                new double[]{l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()});
                        send(SyncMessage.withDim(SyncMessage.entitySpawn(key, ent.getType().name().toLowerCase(),
                                l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch(),
                                ent instanceof LivingEntity ? (float) ((LivingEntity) ent).getHealth() : 20f,
                                ent.getCustomName()), dim));
                    }
                }
            }
            for (String gone : knownLocalEntities) {
                if (!now.contains(gone)) send(SyncMessage.entityDespawn(gone));
            }
            knownLocalEntities.clear();
            knownLocalEntities.addAll(now);
        }
    }

    private static double dist2(double[] a, double x, double y, double z, float yaw, float pitch) {
        double dx = a[0] - x, dy = a[1] - y, dz = a[2] - z;
        return dx * dx + dy * dy + dz * dz + Math.pow(a[3] - yaw, 2) * 0.01 + Math.pow(a[4] - pitch, 2) * 0.01;
    }

    // ====================== 对端消息 → 本端 ======================

    // 同步链路消息在网络线程到达；Bukkit 世界/实体 API 只允许主线程访问
    // （否则 Paper 抛 IllegalStateException: Asynchronous block remove / entity add）。
    // 因此这里只做转发，真正的处理统一调度到主线程。
    private void onSyncMessage(JsonObject m) {
        // m 由读线程逐条新建、不会被复用，直接转发引用安全
        Bukkit.getScheduler().runTask(this, () -> handleSyncMessage(m));
    }

    private void handleSyncMessage(JsonObject m) {
        String t = SyncMessage.t(m);
        switch (t) {
            case "HELLO": {
                getLogger().info("对端服务端已握手: " + SyncMessage.s(m, "side"));
                // 对端（重）连上来：它的已同步区块记录是空的（重启后内存态清零），
                // 本端 pushedChunks 若保留旧会话记录，会把补推请求全部去重跳过，
                // 对端一个区块都收不到（2026-12-27 单独重启基岩端后全图空白）。
                // 必须清空，按当前会话重新全量同步。
                pushedChunks.clear();
                // 补一次延迟上报：对端握手时本端玩家可能还没登录完（启动竞态，
                // 2026-12-27 JavaBot 比链路早一秒上线，镜像名单漏人），
                // 5 秒后再报一次在线玩家，保证基岩端玩家列表完整
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    if (link == null || !link.isConnected()) return;
                    for (Player p : Bukkit.getOnlinePlayers()) {
                        int dim = dimOf(p.getWorld());
                        send(SyncMessage.withDim(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                                p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ(),
                                p.getLocation().getYaw(), p.getLocation().getPitch(), (float) p.getHealth()), dim));
                    }
                }, 100L);
                for (Player p : Bukkit.getOnlinePlayers()) {
                    int dim = dimOf(p.getWorld());
                    send(SyncMessage.withDim(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                            p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ(),
                            p.getLocation().getYaw(), p.getLocation().getPitch(), (float) p.getHealth()), dim));
                }
                if ("java".equals(worldAuthority)) {
                    sendChunksAroundSpawn(syncRadius);
                    // 重生点同步：以 Java 主世界出生点为唯一重生点，基岩端跟随
                    Location sp = Bukkit.getWorlds().get(0).getSpawnLocation();
                    send(SyncMessage.spawnPoint(sp.getX(), sp.getY(), sp.getZ()));
                    // 下界：把传送门落点周边地形也推过去
                    World ne = worldOf(1);
                    if (ne != null) {
                        Location s = Bukkit.getWorlds().get(0).getSpawnLocation();
                        queueChunksAround(1, (s.getBlockX() / 8) >> 4, (s.getBlockZ() / 8) >> 4, 3);
                    }
                } else {
                    send(SyncMessage.syncRequest(syncRadius));
                }
                break;
            }
            case "ADMIN_CFG": {
                // 基岩端同步来的管理员开关与密码（/admin 两端通用）
                adminEnabled = m.has("enabled") && m.get("enabled").getAsBoolean();
                adminPassword = SyncMessage.s(m, "password");
                getLogger().info("管理员配置已同步: enabled=" + adminEnabled);
                break;
            }
            case "PLAYER_JOIN": {
                String id = SyncMessage.s(m, "id");
                String name = SyncMessage.s(m, "name");
                int dim = SyncMessage.dimOf(m);
                // 客户端反复重连时会重复 JOIN：先销毁旧镜像再重建，避免重复实体堆积
                EntityPlayer stale = remotePlayers.remove(id);
                if (stale != null) {
                    broadcastPacket(new PacketPlayOutEntityDestroy(stale.getId()), -1);
                    broadcastPacket(new PacketPlayOutPlayerInfo(PacketPlayOutPlayerInfo.EnumPlayerInfoAction.REMOVE_PLAYER, stale), -1);
                }
                EntityPlayer ep = createVirtualPlayer(id, name,
                        SyncMessage.d(m, "x"), SyncMessage.d(m, "y"), SyncMessage.d(m, "z"),
                        SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch"));
                remotePlayers.put(id, ep);
                remotePlayerDims.put(id, dim);
                broadcastPacket(new PacketPlayOutPlayerInfo(PacketPlayOutPlayerInfo.EnumPlayerInfoAction.ADD_PLAYER, ep), dim);
                broadcastPacket(new PacketPlayOutNamedEntitySpawn(ep), dim);
                getLogger().info("Bedrock 玩家进入: " + name + " dim=" + dim);
                Bukkit.broadcastMessage("§a[Bedrock] " + name + " 加入了游戏");
                break;
            }
            case "PLAYER_QUIT": {
                String id = SyncMessage.s(m, "id");
                EntityPlayer ep = remotePlayers.remove(id);
                remotePlayerDims.remove(id);
                if (ep != null) {
                    broadcastPacket(new PacketPlayOutEntityDestroy(ep.getId()), -1);
                    broadcastPacket(new PacketPlayOutPlayerInfo(PacketPlayOutPlayerInfo.EnumPlayerInfoAction.REMOVE_PLAYER, ep), -1);
                    Bukkit.broadcastMessage("§a[Bedrock] " + ep.getName() + " 退出了游戏");
                }
                break;
            }
            case "CLEAR_MOBS": {
                // 玩家全部退出：清空所有生物与掉落物（无掉落），下次进服世界干净，
                // 开局只靠补充逻辑刷 1 只，不再出现存档里残留的一批
                int removed = 0;
                for (World w : Bukkit.getWorlds()) {
                    for (org.bukkit.entity.Entity ent : w.getEntities()) {
                        if (ent instanceof Player) continue;
                        if (ent instanceof org.bukkit.entity.LivingEntity
                                || ent instanceof org.bukkit.entity.Item) {
                            ent.remove();
                            removed++;
                        }
                    }
                }
                remoteEntities.clear();
                remoteEntityDims.clear();
                knownLocalEntities.clear();
                getLogger().info("玩家全部退出，已清理生物与掉落物 " + removed + " 个");
                break;
            }
            case "PLAYER_MOVE": {
                String id = SyncMessage.s(m, "id");
                EntityPlayer ep = remotePlayers.get(id);
                if (ep != null) {
                    int dim = SyncMessage.dimOf(m);
                    if (dim == 1) netherLastUse = System.currentTimeMillis();
                    Integer prev = remotePlayerDims.get(id);
                    if (prev == null || prev != dim) {
                        // Bedrock 玩家切换维度：对所有 Java 客户端销毁旧镜像，在目标维度重见
                        mirrorDimSwitch(id, ep, dim);
                    }
                    ep.setLocation(SyncMessage.d(m, "x"), SyncMessage.d(m, "y"), SyncMessage.d(m, "z"),
                            SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch"));
                    broadcastPacket(new PacketPlayOutEntityTeleport(ep), dim);
                }
                break;
            }
            case "ENTITY_SPAWN": {
                String key = SyncMessage.s(m, "key");
                double x = SyncMessage.d(m, "x"), y = SyncMessage.d(m, "y"), z = SyncMessage.d(m, "z");
                int dim = SyncMessage.dimOf(m);
                org.bukkit.entity.Entity ent = remoteEntities.get(key);
                if (ent == null) {
                    String javaType = SyncMessage.s(m, "type");
                    org.bukkit.entity.EntityType type;
                    try {
                        type = org.bukkit.entity.EntityType.valueOf(javaType.replace("minecraft:", "").toUpperCase());
                    } catch (Exception ex) {
                        type = org.bukkit.entity.EntityType.PIG;
                    }
                    World w = worldOf(dim);
                    if (w == null) break;
                    // 生物密度上限：附近同类型生物已达上限时不再生成，
                    // 防止桥接镜像往返导致生物无限堆积（2026-12-26 冒猪事件）。
                    if (nearbyMobCount(w, type, x, y, z) >= MOB_DENSITY_CAP) {
                        break;
                    }
                    ent = w.spawnEntity(new Location(w, x, y, z), type);
                    ent.setCustomName(SyncMessage.s(m, "name"));
                    remoteEntities.put(key, ent);
                    remoteEntityDims.put(key, dim);
                } else {
                    Integer prev = remoteEntityDims.get(key);
                    if (prev != null && prev != dim) {
                        // 镜像生物换维度：旧的移除，目标维度重新生成
                        ent.remove();
                        remoteEntities.remove(key);
                        remoteEntityDims.put(key, dim);
                        World w = worldOf(dim);
                        if (w == null) break;
                        try {
                            org.bukkit.entity.EntityType type = org.bukkit.entity.EntityType.valueOf(
                                    SyncMessage.s(m, "type").replace("minecraft:", "").toUpperCase());
                            ent = w.spawnEntity(new Location(w, x, y, z), type);
                            remoteEntities.put(key, ent);
                        } catch (Exception ignored) {}
                    } else {
                        ent.teleport(new Location(ent.getWorld(), x, y, z,
                                SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch")));
                    }
                }
                break;
            }
            case "ENTITY_MOVE": {
                org.bukkit.entity.Entity ent = remoteEntities.get(SyncMessage.s(m, "key"));
                if (ent != null) {
                    ent.teleport(new Location(ent.getWorld(), SyncMessage.d(m, "x"),
                            SyncMessage.d(m, "y"), SyncMessage.d(m, "z"),
                            SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch")));
                }
                break;
            }
            case "ENTITY_DESPAWN": {
                String key = SyncMessage.s(m, "key");
                if (key.startsWith("java:")) {
                    // Nukkit 端主动删除的本地生物（范围清理/卡方块清理）→ 无掉落移除，
                    // 避免其留在 Java 世界窒息死亡掉落（"猪走远变猪肉"根因）
                    try {
                        int jid = Integer.parseInt(key.substring(5));
                        org.bukkit.entity.Entity jent = findEntity(jid);
                        if (jent != null) jent.remove();
                    } catch (NumberFormatException ignored) {}
                    break;
                }
                org.bukkit.entity.Entity ent = remoteEntities.remove(key);
                remoteEntityDims.remove(key);
                if (ent != null) ent.remove();
                break;
            }
            case "CHAT": {
                Bukkit.broadcastMessage("§a[Bedrock] §f" + SyncMessage.s(m, "name")
                        + "§7: " + SyncMessage.s(m, "msg"));
                break;
            }
            case "BLOCK_CHANGE": {
                applyBlockChange(SyncMessage.i(m, "x"), SyncMessage.i(m, "y"), SyncMessage.i(m, "z"),
                        SyncMessage.i(m, "state"), SyncMessage.dimOf(m));
                break;
            }
            case "DAMAGE": {
                String target = SyncMessage.s(m, "target");
                float amount = SyncMessage.f(m, "amount");
                if (target.startsWith("java:")) {
                    int eid = Integer.parseInt(target.substring(5));
                    org.bukkit.entity.Entity ent = findEntity(eid);
                    if (ent instanceof LivingEntity) {
                        LivingEntity le = (LivingEntity) ent;
                        le.damage(amount);
                    }
                } else if (target.startsWith("nukkit:")) {
                    // Nukkit 侧生物被基岩玩家伤害 → 同步到本地镜像实体
                    // （掉落在 Nukkit 侧原生生成，本端死亡不重复掉落）
                    org.bukkit.entity.Entity ent = remoteEntities.get(target);
                    if (ent instanceof LivingEntity) {
                        ((LivingEntity) ent).damage(amount);
                    }
                } else {
                    Player p = Bukkit.getPlayer(UUID.fromString(target));
                    if (p != null) p.damage(amount);
                }
                break;
            }
            case "CHUNK": {
                if ("java".equals(worldAuthority)) break;
                applyChunk(SyncMessage.i(m, "cx"), SyncMessage.i(m, "cz"), SyncMessage.s(m, "data"));
                break;
            }
            case "SYNC_REQUEST": {
                if ("java".equals(worldAuthority)) {
                    if (m.has("cx") && m.has("cz")) {
                        int rcx = SyncMessage.i(m, "cx"), rcz = SyncMessage.i(m, "cz");
                        int r = Math.min(4, SyncMessage.i(m, "radius"));
                        // 修复：请求可能来自下界/末地玩家，必须按消息里的 dim 取对应世界，
                        // 不能写死主世界（否则下界区块永远同步不过去，客户端卡「生成地形」）
                        int rdim = m.has("dim") ? SyncMessage.dimOf(m) : 0;
                        World rw = rdim == 1 ? ensureNetherWorld() : (rdim == 2 ? ensureEndWorld() : worldOf(rdim));
                        if (rw == null) break;
                        // force 缺省 true（兼容旧对端）：true=强制重推（修复存档坏地形），
                        // false=去重补推（单一地形来源的例行补推，避免重复推送风暴）
                        boolean force = !m.has("force") || m.get("force").getAsBoolean();
                        if (force) {
                            getLogger().info("收到区块强制补推请求 dim=" + rdim + " (" + rcx + "," + rcz + ") 半径 " + r);
                            forcePushChunks(rw, rdim, rcx, rcz, r * 2 + 1);
                        } else {
                            getLogger().info("收到区块补推请求 dim=" + rdim + " (" + rcx + "," + rcz + ") 半径 " + r + "（去重）");
                            queueChunksAround(rdim, rcx, rcz, r);
                        }
                    } else {
                        sendChunksAroundSpawn(Math.min(6, SyncMessage.i(m, "radius")));
                    }
                }
                break;
            }
            case "DIM_TRAVEL": {
                // Bedrock 玩家踩进传送门：计算目标维度落点，传送 Java 镜像并回复坐标
                String id = SyncMessage.s(m, "id");
                int dim = SyncMessage.i(m, "dim");
                String kind = m.has("kind") ? m.get("kind").getAsString() : null;
                double x = SyncMessage.d(m, "x"), z = SyncMessage.d(m, "z");
                boolean endTravel = "end".equals(kind);
                // 下界/末地按需加载：平时不加载，玩家踩门时才加载
                World w = dim == 1 ? ensureNetherWorld() : (dim == 2 ? ensureEndWorld() : worldOf(dim));
                if (w == null) break;
                if (endTravel) {
                    // dim 字段是目标维度：2=进末地（落点由末地主岛出生点决定），0=回主世界入口
                    if (dim == 2) {
                        endReturnPoints.put(id, new double[]{x, z});
                        int[] g = endSpawnGround(w);
                        x = g[0] + 0.5;
                        z = g[2] + 0.5;
                    } else {
                        double[] ret = endReturnPoints.remove(id);
                        if (ret != null) {
                            x = Math.floor(ret[0]) + 3.5;
                            z = ret[1];
                        }
                    }
                }
                int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
                int y;
                if (dim == 1) {
                    // 玩家足印跨 2×2 四列，单列检查不够（会埋头窒息）；
                    // 在落点附近螺旋搜索足印全净空、且不与传送门重叠的安全点
                    int[] s = netherSafeSpot(w, bx, bz);
                    bx = s[0]; bz = s[2];
                    x = bx + 0.5; z = bz + 0.5;
                    y = s[1];
                } else {
                    y = w.getHighestBlockYAt(bx, bz) + 1;
                }
                EntityPlayer ep = remotePlayers.get(id);
                if (ep != null) {
                    Integer prev = remotePlayerDims.get(id);
                    ep.setLocation(x, y, z, 0f, 0f);
                    if (prev == null || prev != dim) mirrorDimSwitch(id, ep, dim);
                }
                // 2026-12-30 用户指令：基岩端地狱传送太慢，先只推落点 1 个区块就通知
                // 传送（传送等待从 9×83KB 降到 1×83KB）。基岩端会在 DIM_READY 里把
                // 落点区块直发客户端后再传送，不会掉虚空；其余 3×3 在 dimReady 之后
                // 补推，走基岩端突发队列（2 块/tick）跟上
                forcePushChunks(w, dim, bx >> 4, bz >> 4, 1);
                send(SyncMessage.dimReady(id, dim, x, y, z));
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dz == 0) continue;
                        pushChunk(w, dim, (bx >> 4) + dx, (bz >> 4) + dz);
                    }
                }
                getLogger().info("传送门旅行: " + id + " -> dim" + dim + " (" + bx + "," + y + "," + bz + ")");
                break;
            }
            case "PLAYER_DIM": {
                // 对端真实玩家换维度：刷新该玩家的镜像可见性
                String id = SyncMessage.s(m, "id");
                EntityPlayer ep = remotePlayers.get(id);
                if (ep != null) {
                    int dim = SyncMessage.i(m, "dim");
                    Integer prev = remotePlayerDims.get(id);
                    remotePlayerDims.put(id, dim);
                    if (prev == null || prev != dim) mirrorDimSwitch(id, ep, dim);
                }
                break;
            }
            case "DIM_SYNC": {
                // 对端维度世界刚就绪：强制重推该维度的落点地形 + 传送门方块
                if (!"java".equals(worldAuthority)) break;
                int dim = SyncMessage.i(m, "dim");
                World w = worldOf(dim);
                if (w == null) break;
                Location s = Bukkit.getWorlds().get(0).getSpawnLocation();
                if (dim == 1) {
                    int nx = s.getBlockX() / 8, nz = s.getBlockZ() / 8;
                    forcePushChunks(w, dim, (nx >> 4) - 3, (nz >> 4) - 3, 7);
                } else if (dim == 2) {
                    // 末地主岛：以 (0,0) 为中心重推
                    forcePushChunks(w, dim, -3, -3, 7);
                } else {
                    forcePushChunks(w, dim, (s.getBlockX() >> 4) - 3, (s.getBlockZ() >> 4) - 3, 7);
                }
                int[] anchor = portalAnchors.get(dim);
                if (anchor != null) resendPortal(w, dim, anchor[0], anchor[1], anchor[2]);
                getLogger().info("维度同步重推完成 dim=" + dim);
                break;
            }
            default:
                break;
        }
    }

    private void applyBlockChange(int x, int y, int z, int state, int dim) {
        World w = worldOf(dim);
        if (w == null) return;
        Block b = w.getBlockAt(x, y, z);
        IBlockData data = stateToData(state);
        if (data == null) return;
        suppressBlockEvents = true;
        try {
            b.setBlockData(CraftBlockData.fromData(data), false);
        } finally {
            suppressBlockEvents = false;
        }
    }

    private void applyChunk(int cx, int cz, String dataB64) {
        try {
            byte[] columns = BedrockChunkCodec.decompressB64(dataB64);
            int[] blocks = BedrockChunkCodec.decode(columns);
            // 全空气的区块不是真实地形，应用会砸出虚空洞，直接丢弃
            boolean allAir = true;
            for (int i = 0; i < blocks.length; i++) {
                if (blocks[i] != 0) { allAir = false; break; }
            }
            if (allAir) {
                getLogger().warning("收到全空气区块 (" + cx + "," + cz + ")，已丢弃");
                return;
            }
            World w = Bukkit.getWorlds().get(0);
            suppressBlockEvents = true;
            try {
                for (int i = 0; i < blocks.length; i++) {
                    // 编解码约定 blocks[y*256 + z*16 + x]（见 BedrockChunkCodec）
                    int y = i >>> 8, rem = i & 0xFF;
                    int z = (cz << 4) | (rem >>> 4), x = (cx << 4) | (rem & 0x0F);
                    IBlockData data = stateToData(mapper.bedrockToState(blocks[i] >>> 4, blocks[i] & 0x0F));
                    if (data != null) {
                        w.getBlockAt(x, y, z).setBlockData(CraftBlockData.fromData(data), false);
                    }
                }
            } finally {
                suppressBlockEvents = false;
            }
        } catch (Exception e) {
            getLogger().warning("应用区块失败 (" + cx + "," + cz + "): " + e.getMessage());
        }
    }

    private void sendChunksAroundSpawn(int radius) {
        World w = Bukkit.getWorlds().get(0);
        Location spawn = w.getSpawnLocation();
        int pcx = spawn.getBlockX() >> 4, pcz = spawn.getBlockZ() >> 4;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                pushChunk(w, 0, pcx + dx, pcz + dz);
            }
        }
    }

    /** 玩家走到没同步过的区块时，把周边地形补推给基岩端（按维度独立去重） */
    private void queueChunksAround(int dim, int pcx, int pcz, int radius) {
        if (link == null || !link.isConnected()) return;
        World w = worldOf(dim);
        if (w == null) return;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int cx = pcx + dx, cz = pcz + dz;
                String key = dim + ":" + cx + "," + cz;
                if (pushedChunks.contains(key)) continue;
                // 只有真正推送成功才标记已推：跳过（未生成）或发送失败都不标记，
                // 否则该区块永远不会再补推，客户端表现为"死活不加载"
                if (pushChunk(w, dim, cx, cz)) {
                    pushedChunks.add(key);
                }
            }
        }
    }

    /** 推送单个区块；返回是否真正发出（false=未生成跳过或发送失败，允许重试） */
    private boolean pushChunk(World w, int dim, int cx, int cz) {
        // 世界可能已被按需卸载（下界），跳过避免对已卸载世界读写
        if (Bukkit.getWorld(w.getName()) == null) return false;
        int[] raw = new int[BedrockChunkCodec.HEIGHT * 256];
        java.util.List<int[]> unknown = new java.util.ArrayList<>(); // 未知新版本方块 (x,y,z)
        for (int y = 0; y < BedrockChunkCodec.HEIGHT; y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int sid = stateId(w.getBlockAt((cx << 4) + x, y, (cz << 4) + z));
                    raw[y * 256 + z * 16 + x] = mapper.stateToBedrock(sid);
                    if (mapper.isUnknownState(sid)) {
                        unknown.add(new int[]{(cx << 4) + x, y, (cz << 4) + z});
                    }
                }
            }
        }
        // 全空气说明该区块在 Java 端未生成（空记录），推过去会在基岩端砸出虚空洞，跳过
        boolean allAir = true;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] != 0) { allAir = false; break; }
        }
        if (allAir) {
            getLogger().info("跳过未生成区块 (" + cx + "," + cz + ") dim=" + dim);
            return false;
        }
        try {
            send(SyncMessage.withDim(SyncMessage.chunk(cx, cz,
                    BedrockChunkCodec.compressB64(BedrockChunkCodec.encode(raw))), dim));
        } catch (Exception e) {
            getLogger().warning("推送区块失败 (" + cx + "," + cz + "): " + e.getMessage());
            return false;
        }
        // 区块就位后再登记新版本方块（Nukkit 端应用区块时会先清旧登记，顺序不能反）
        for (int[] p : unknown) {
            int sid = stateId(w.getBlockAt(p[0], p[1], p[2]));
            if (mapper.isUnknownState(sid)) {
                send(SyncMessage.withDim(SyncMessage.unkBlock(p[0], p[1], p[2], mapper.unknownName(sid)), dim));
            }
        }
        return true;
    }

    /** 不去重强制推送 size*size 区块（DIM_SYNC 补推用）；只有推送成功才标记，未生成的允许后续重试 */
    private void forcePushChunks(World w, int dim, int pcx, int pcz, int size) {
        for (int dx = 0; dx < size; dx++) {
            for (int dz = 0; dz < size; dz++) {
                if (pushChunk(w, dim, pcx + dx, pcz + dz)) {
                    pushedChunks.add(dim + ":" + (pcx + dx) + "," + (pcz + dz));
                }
            }
        }
    }

    /** 按传送门布局把当前世界方块状态重发给基岩端（Nukkit 下界晚就绪时补救） */
    private void resendPortal(World w, int dim, int x, int y, int z) {
        suppressBlockEvents = true;
        try {
            for (int dx = 0; dx < 4; dx++) {
                for (int dy = -1; dy <= 4; dy++) {
                    boolean frame = dx == 0 || dx == 3 || dy == -1 || dy == 4;
                    if (dy == -1) {
                        sendPortalBlockAt(w, dim, x + dx - 1, y - 1, z);
                        sendPortalBlockAt(w, dim, x + dx, y - 1, z);
                    } else if (frame || (dx >= 1 && dx <= 2 && dy >= 0 && dy <= 3)) {
                        sendPortalBlockAt(w, dim, x + dx, y + dy, z);
                    }
                }
            }
        } finally {
            suppressBlockEvents = false;
        }
    }

    private void sendPortalBlockAt(World w, int dim, int x, int y, int z) {
        Block b = w.getBlockAt(x, y, z);
        send(SyncMessage.withDim(SyncMessage.blockChange(x, y, z, stateId(b), "java:portal"), dim));
    }

    private EntityPlayer createVirtualPlayer(String id, String name, double x, double y, double z, float yaw, float pitch) {
        UUID uuid = uuidOf(id);
        WorldServer ws = ((CraftWorld) Bukkit.getWorlds().get(0)).getHandle();
        GameProfile profile = new GameProfile(uuid, name);
        EntityPlayer ep = new EntityPlayer(MinecraftServer.getServer(), ws, profile, new PlayerInteractManager(ws));
        ep.setLocation(x, y, z, yaw, pitch);
        return ep;
    }

    private void spawnVirtualPlayerTo(EntityPlayer ep, Player target) {
        PlayerConnectionHolder.send(target,
                new PacketPlayOutPlayerInfo(PacketPlayOutPlayerInfo.EnumPlayerInfoAction.ADD_PLAYER, ep));
        PlayerConnectionHolder.send(target, new PacketPlayOutNamedEntitySpawn(ep));
    }

    /** 镜像玩家换维度：所有 Java 客户端移除旧镜像，仅目标维度的客户端重新可见 */
    private void mirrorDimSwitch(String id, EntityPlayer ep, int dim) {
        remotePlayerDims.put(id, dim);
        broadcastPacket(new PacketPlayOutEntityDestroy(ep.getId()), -1);
        broadcastPacket(new PacketPlayOutPlayerInfo(PacketPlayOutPlayerInfo.EnumPlayerInfoAction.REMOVE_PLAYER, ep), -1);
        broadcastPacket(new PacketPlayOutPlayerInfo(PacketPlayOutPlayerInfo.EnumPlayerInfoAction.ADD_PLAYER, ep), dim);
        broadcastPacket(new PacketPlayOutNamedEntitySpawn(ep), dim);
    }

    private static final class PlayerConnectionHolder {
        static void send(Player p, Packet<?> packet) {
            ((CraftPlayer) p).getHandle().playerConnection.sendPacket(packet);
        }
    }

    /** dim=-1 表示广播给所有玩家（如移除包），否则只发给同维度玩家 */
    private void broadcastPacket(Packet<?> packet, int dim) {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (dim >= 0 && dimOf(p.getWorld()) != dim) continue;
            PlayerConnectionHolder.send(p, packet);
        }
    }

    private org.bukkit.entity.Entity findEntity(int eid) {
        // 用 NMS 的 entitiesById 索引做 O(1) 查找；全量 getEntities() 扫描
        // 在实体多时会卡死主线程（曾触发看门狗强制重启）
        for (World w : Bukkit.getWorlds()) {
            net.minecraft.server.v1_14_R1.Entity nms =
                    ((org.bukkit.craftbukkit.v1_14_R1.CraftWorld) w).getHandle().getEntity(eid);
            if (nms != null) return nms.getBukkitEntity();
        }
        return null;
    }

    private int stateId(Block b) {
        BlockData bd = b.getBlockData();
        return net.minecraft.server.v1_14_R1.Block.getCombinedId(((CraftBlockData) bd).getState());
    }

    private IBlockData stateToData(int stateId) {
        if (stateId < 0 || stateId >= mapper.stateCount()) return null;
        return net.minecraft.server.v1_14_R1.Block.getByCombinedId(stateId);
    }

    private void send(JsonObject msg) {
        if (link != null) link.send(msg);
    }

    private static UUID uuidOf(String s) {
        try { return UUID.fromString(s); } catch (Exception e) { return UUID.nameUUIDFromBytes(s.getBytes(StandardCharsets.UTF_8)); }
    }
}

