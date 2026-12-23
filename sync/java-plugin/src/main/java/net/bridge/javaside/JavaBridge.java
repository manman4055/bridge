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
    /** 对端生物 key -> Bukkit 实体 */
    private final Map<String, org.bukkit.entity.Entity> remoteEntities = new LinkedHashMap<>();
    /** 本地玩家上次广播位置 */
    private final Map<String, double[]> lastPlayerMove = new HashMap<>();
    /** 本地生物上次广播位置 */
    private final Map<Long, double[]> lastEntityMove = new HashMap<>();
    /** 上一次扫描到的本地生物 key */
    private final Set<String> knownLocalEntities = new HashSet<>();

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
        // 给新加入的 Java 玩家补发已缓存的 Bedrock 虚拟玩家与生物
        for (EntityPlayer v : remotePlayers.values()) {
            spawnVirtualPlayerTo(v, p);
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
        send(SyncMessage.blockChange(b.getX(), b.getY(), b.getZ(), state, "java:" + action));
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
            World world = Bukkit.getWorlds().get(0);
            for (Player p : Bukkit.getOnlinePlayers()) {
                Location l = p.getLocation();
                String id = p.getUniqueId().toString();
                double[] last = lastPlayerMove.get(id);
                if (last == null || dist2(last, l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()) > 0.0025) {
                    lastPlayerMove.put(id, new double[]{l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()});
                    send(SyncMessage.playerMove(id, l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()));
                }
            }
            Set<String> now = new HashSet<>();
            for (org.bukkit.entity.Entity ent : world.getEntities()) {
                if (ent instanceof Player || remoteEntities.containsValue(ent)) continue;
                String key = "java:" + ent.getEntityId();
                now.add(key);
                Location l = ent.getLocation();
                double[] last = lastEntityMove.get((long) ent.getEntityId());
                if (last == null || dist2(last, l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()) > 0.01
                        || !knownLocalEntities.contains(key)) {
                    lastEntityMove.put((long) ent.getEntityId(),
                            new double[]{l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()});
                    send(SyncMessage.entitySpawn(key, ent.getType().name().toLowerCase(),
                            l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch(),
                            ent instanceof LivingEntity ? (float) ((LivingEntity) ent).getHealth() : 20f,
                            ent.getCustomName()));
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
                    send(SyncMessage.playerJoin(p.getUniqueId().toString(), p.getName(),
                            p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ(),
                            p.getLocation().getYaw(), p.getLocation().getPitch(), (float) p.getHealth()));
                }
                if ("java".equals(worldAuthority)) {
                    sendChunksAroundSpawn(syncRadius);
                } else {
                    send(SyncMessage.syncRequest(syncRadius));
                }
                break;
            }
            case "PLAYER_JOIN": {
                String id = SyncMessage.s(m, "id");
                String name = SyncMessage.s(m, "name");
                EntityPlayer ep = createVirtualPlayer(id, name,
                        SyncMessage.d(m, "x"), SyncMessage.d(m, "y"), SyncMessage.d(m, "z"),
                        SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch"));
                remotePlayers.put(id, ep);
                broadcastPacket(new PacketPlayOutPlayerInfo(PacketPlayOutPlayerInfo.EnumPlayerInfoAction.ADD_PLAYER, ep));
                broadcastPacket(new PacketPlayOutNamedEntitySpawn(ep));
                getLogger().info("Bedrock 玩家进入: " + name);
                Bukkit.broadcastMessage("§a[Bedrock] " + name + " 加入了游戏");
                break;
            }
            case "PLAYER_QUIT": {
                String id = SyncMessage.s(m, "id");
                EntityPlayer ep = remotePlayers.remove(id);
                if (ep != null) {
                    broadcastPacket(new PacketPlayOutEntityDestroy(ep.getId()));
                    broadcastPacket(new PacketPlayOutPlayerInfo(PacketPlayOutPlayerInfo.EnumPlayerInfoAction.REMOVE_PLAYER, ep));
                    Bukkit.broadcastMessage("§a[Bedrock] " + ep.getName() + " 退出了游戏");
                }
                break;
            }
            case "PLAYER_MOVE": {
                EntityPlayer ep = remotePlayers.get(SyncMessage.s(m, "id"));
                if (ep != null) {
                    ep.setLocation(SyncMessage.d(m, "x"), SyncMessage.d(m, "y"), SyncMessage.d(m, "z"),
                            SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch"));
                    broadcastPacket(new PacketPlayOutEntityTeleport(ep));
                }
                break;
            }
            case "ENTITY_SPAWN": {
                String key = SyncMessage.s(m, "key");
                double x = SyncMessage.d(m, "x"), y = SyncMessage.d(m, "y"), z = SyncMessage.d(m, "z");
                org.bukkit.entity.Entity ent = remoteEntities.get(key);
                if (ent == null) {
                    String javaType = SyncMessage.s(m, "type");
                    org.bukkit.entity.EntityType type;
                    try {
                        type = org.bukkit.entity.EntityType.valueOf(javaType.replace("minecraft:", "").toUpperCase());
                    } catch (Exception ex) {
                        type = org.bukkit.entity.EntityType.PIG;
                    }
                    World w = Bukkit.getWorlds().get(0);
                    ent = w.spawnEntity(new Location(w, x, y, z), type);
                    ent.setCustomName(SyncMessage.s(m, "name"));
                    remoteEntities.put(key, ent);
                } else {
                    ent.teleport(new Location(ent.getWorld(), x, y, z,
                            SyncMessage.f(m, "yaw"), SyncMessage.f(m, "pitch")));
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
                org.bukkit.entity.Entity ent = remoteEntities.remove(SyncMessage.s(m, "key"));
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
                        SyncMessage.i(m, "state"));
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
                    sendChunksAroundSpawn(Math.min(6, SyncMessage.i(m, "radius")));
                }
                break;
            }
            default:
                break;
        }
    }

    private void applyBlockChange(int x, int y, int z, int state) {
        World w = Bukkit.getWorlds().get(0);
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
            World w = Bukkit.getWorlds().get(0);
            suppressBlockEvents = true;
            try {
                for (int i = 0; i < blocks.length; i++) {
                    int y = i >>> 8, rem = i & 0xFF;
                    int x = (cx << 4) | (rem >>> 4), z = (cz << 4) | (rem & 0x0F);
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
                int cx = pcx + dx, cz = pcz + dz;
                int[] raw = new int[BedrockChunkCodec.HEIGHT * 256];
                for (int y = 0; y < BedrockChunkCodec.HEIGHT; y++) {
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            raw[y * 256 + z * 16 + x] =
                                    mapper.stateToBedrock(stateId(w.getBlockAt((cx << 4) + x, y, (cz << 4) + z)));
                        }
                    }
                }
                try {
                    send(SyncMessage.chunk(cx, cz,
                            BedrockChunkCodec.compressB64(BedrockChunkCodec.encode(raw))));
                } catch (Exception ignored) {}
            }
        }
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

    private static final class PlayerConnectionHolder {
        static void send(Player p, Packet<?> packet) {
            ((CraftPlayer) p).getHandle().playerConnection.sendPacket(packet);
        }
    }

    private void broadcastPacket(Packet<?> packet) {
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerConnectionHolder.send(p, packet);
        }
    }

    private org.bukkit.entity.Entity findEntity(int eid) {
        for (org.bukkit.entity.Entity ent : Bukkit.getWorlds().get(0).getEntities()) {
            if (ent.getEntityId() == eid) return ent;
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
