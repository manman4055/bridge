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
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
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
        // 服务器世界加载完成后：在主世界出生点与下界对应位置各建一座传送门
        Bukkit.getScheduler().runTaskLater(this, this::buildPortals, 100L);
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

    @EventHandler
    public void onChat(AsyncPlayerChatEvent e) {
        send(SyncMessage.chat(e.getPlayer().getName(), e.getMessage()));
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
        int state = stateId(b);
        send(SyncMessage.withDim(SyncMessage.blockChange(b.getX(), b.getY(), b.getZ(), state, "java:" + action),
                dimOf(b.getWorld())));
    }

    /** 0=主世界, 1=下界 */
    private static int dimOf(World w) {
        return w != null && w.getEnvironment() == World.Environment.NETHER ? 1 : 0;
    }

    private static World worldOf(int dim) {
        if (dim == 1) {
            for (World w : Bukkit.getWorlds()) {
                if (w.getEnvironment() == World.Environment.NETHER) return w;
            }
            return null;
        }
        return Bukkit.getWorlds().get(0);
    }

    // ====================== 传送门 ======================

    /** 在主世界出生点旁与下界对应位置（÷8 坐标）各建一座黑曜石传送门 */
    private void buildPortals() {
        try {
            World ow = Bukkit.getWorlds().get(0);
            Location s = ow.getSpawnLocation();
            int px = s.getBlockX() + 3, pz = s.getBlockZ() + 3;
            int py = ow.getHighestBlockYAt(px, pz) + 1;
            buildPortal(ow, px, py, pz, 0);
            portalAnchors.put(0, new int[]{px, py, pz});
            World ne = worldOf(1);
            if (ne == null) {
                getLogger().warning("未找到下界世界（allow-nether=false?），传送门仅建主世界");
                return;
            }
            int nx = s.getBlockX() / 8, nz = s.getBlockZ() / 8;
            int ny = netherGroundY(ne, nx, nz);
            buildPortal(ne, nx, ny, nz, 1);
            portalAnchors.put(1, new int[]{nx, ny, nz});
            getLogger().info("传送门已就绪: 主世界(" + px + ") / 下界(" + nx + "," + nz + ")");
        } catch (Exception e) {
            getLogger().warning("建传送门失败: " + e.getMessage());
        }
    }

    /** 下界安全落点：从 y=33 起向上找第一块实心方块 */
    private static int netherGroundY(World w, int x, int z) {
        for (int y = 33; y < 126; y++) {
            if (w.getBlockAt(x, y, z).getType().isSolid() && !w.getBlockAt(x, y + 1, z).getType().isSolid()) return y + 1;
        }
        return 64;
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

    @EventHandler
    public void onDamage(EntityDamageByEntityEvent e) {
        org.bukkit.entity.Entity victim = e.getEntity();
        String target = victim instanceof Player
                ? victim.getUniqueId().toString() : "java:" + victim.getEntityId();
        String by = e.getDamager() instanceof Player
                ? e.getDamager().getUniqueId().toString() : "java:" + e.getDamager().getEntityId();
        send(SyncMessage.damage(target, by, (float) e.getDamage()));
    }

    private void tick() {
        if (link != null && link.isConnected()) {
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
                for (Player p : Bukkit.getOnlinePlayers()) {
                    int dim = dimOf(p.getWorld());
                    send(SyncMessage.withDim(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                            p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ(),
                            p.getLocation().getYaw(), p.getLocation().getPitch(), (float) p.getHealth()), dim));
                }
                if ("java".equals(worldAuthority)) {
                    sendChunksAroundSpawn(syncRadius);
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
            case "PLAYER_JOIN": {
                String id = SyncMessage.s(m, "id");
                String name = SyncMessage.s(m, "name");
                int dim = SyncMessage.dimOf(m);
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
            case "PLAYER_MOVE": {
                String id = SyncMessage.s(m, "id");
                EntityPlayer ep = remotePlayers.get(id);
                if (ep != null) {
                    int dim = SyncMessage.dimOf(m);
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
                        // force 缺省 true（兼容旧对端）：true=强制重推（修复存档坏地形），
                        // false=去重补推（单一地形来源的例行补推，避免重复推送风暴）
                        boolean force = !m.has("force") || m.get("force").getAsBoolean();
                        if (force) {
                            getLogger().info("收到区块强制补推请求 (" + rcx + "," + rcz + ") 半径 " + r);
                            forcePushChunks(Bukkit.getWorlds().get(0), 0, rcx, rcz, r * 2 + 1);
                        } else {
                            getLogger().info("收到区块补推请求 (" + rcx + "," + rcz + ") 半径 " + r + "（去重）");
                            queueChunksAround(0, rcx, rcz, r);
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
                double x = SyncMessage.d(m, "x"), z = SyncMessage.d(m, "z");
                World w = worldOf(dim);
                if (w == null) break;
                int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
                int y = dim == 1 ? netherGroundY(w, bx, bz)
                        : w.getHighestBlockYAt(bx, bz) + 1;
                EntityPlayer ep = remotePlayers.get(id);
                if (ep != null) {
                    Integer prev = remotePlayerDims.get(id);
                    ep.setLocation(x, y, z, 0f, 0f);
                    if (prev == null || prev != dim) mirrorDimSwitch(id, ep, dim);
                }
                queueChunksAround(dim, bx >> 4, bz >> 4, 2);
                send(SyncMessage.dimReady(id, dim, x, y, z));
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
                } else {
                    forcePushChunks(w, dim, (s.getBlockX() >> 4) - 3, (s.getBlockZ() >> 4) - 3, 7);
                }
                int[] anchor = portalAnchors.get(dim);
                if (anchor != null) resendPortal(w, dim, anchor[0], anchor[1], anchor[2]);
                getLogger().info("下界同步重推完成 dim=" + dim);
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
                pushedChunks.add(key);
                pushChunk(w, dim, cx, cz);
            }
        }
    }

    private void pushChunk(World w, int dim, int cx, int cz) {
        int[] raw = new int[BedrockChunkCodec.HEIGHT * 256];
        for (int y = 0; y < BedrockChunkCodec.HEIGHT; y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    raw[y * 256 + z * 16 + x] =
                            mapper.stateToBedrock(stateId(w.getBlockAt((cx << 4) + x, y, (cz << 4) + z)));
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
            return;
        }
        try {
            send(SyncMessage.withDim(SyncMessage.chunk(cx, cz,
                    BedrockChunkCodec.compressB64(BedrockChunkCodec.encode(raw))), dim));
        } catch (Exception e) {
            getLogger().warning("推送区块失败 (" + cx + "," + cz + "): " + e.getMessage());
        }
    }

    /** 不去重强制推送 size*size 区块（DIM_SYNC 补推用）；推送或跳过都标记已推，防止重复请求 */
    private void forcePushChunks(World w, int dim, int pcx, int pcz, int size) {
        for (int dx = 0; dx < size; dx++) {
            for (int dz = 0; dz < size; dz++) {
                pushedChunks.add(dim + ":" + (pcx + dx) + "," + (pcz + dz));
                pushChunk(w, dim, pcx + dx, pcz + dz);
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
        for (World w : Bukkit.getWorlds()) {
            for (org.bukkit.entity.Entity ent : w.getEntities()) {
                if (ent.getEntityId() == eid) return ent;
            }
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
