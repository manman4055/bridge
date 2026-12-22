package net.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 互通桥主服务：
 * <ul>
 *   <li>RakNet UDP 19132 监听 Bedrock 0.14.3 客户端</li>
 *   <li>每个 Bedrock 客户端对应一个 Java 1.14.4 离线客户端会话，连向权威 Java 服务端</li>
 *   <li>方块 / 物品 ID 通过已有的三层映射表互转</li>
 * </ul>
 */
public final class BridgeServer implements RakNet.Listener {

    /** 登录鉴权钩子：后续接入双端登录插件（AuthMe / 白名单 / 密码）时替换实现即可 */
    public interface AuthHook {
        boolean allow(String username, String address, String[] loginHeader);
    }

    private final String javaHost;
    private final int javaPort;
    private final int bedrockPort;
    private final RakNet raknet;
    private final MappingStore mappingStore;
    private final BlockTranslator translator;
    private final ChunkConverter chunkConverter;
    private final String[] stateNames;
    private final int[][] stateCache;

    private final Map<String, BedrockClient> clients = new ConcurrentHashMap<>();
    private AuthHook authHook = (username, address, header) -> true;

    public BridgeServer(String javaHost, int javaPort, int bedrockPort) throws IOException {
        this.javaHost = javaHost;
        this.javaPort = javaPort;
        this.bedrockPort = bedrockPort;
        this.mappingStore = MappingStore.load();
        this.translator = new BlockTranslator(mappingStore);
        this.chunkConverter = new ChunkConverter(mappingStore);
        this.raknet = new RakNet(bedrockPort, this);

        // 加载 1.14.4 blockStateId → 名称表，预处理成 Bedrock (id<<4)|meta 缓存
        java.io.InputStream in = BridgeServer.class.getResourceAsStream("/mappings/java114_states.json");
        if (in == null) throw new IOException("缺少资源 /mappings/java114_states.json");
        com.google.gson.Gson gson = new com.google.gson.Gson();
        List<String> names = gson.fromJson(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8),
                new com.google.gson.reflect.TypeToken<List<String>>() {}.getType());
        this.stateNames = names.toArray(new String[0]);
        this.stateCache = new int[stateNames.length][];
        for (int i = 0; i < stateNames.length; i++) {
            String name = stateNames[i];
            if (name == null || name.equals("air") || name.equals("cave_air")) {
                stateCache[i] = new int[]{0, 0};
            } else {
                MappingStore.BlockMapping m = mappingStore.block(name);
                int id = m.bedrockId == MappingStore.UNKNOWN_BLOCK_ID ? 1 : m.bedrockId;
                stateCache[i] = new int[]{id, m.meta & 0x0F};
            }
        }
    }

    public void setAuthHook(AuthHook hook) {
        this.authHook = hook;
    }

    public AuthHook getAuthHook() {
        return authHook;
    }

    public String getJavaHost() { return javaHost; }
    public int getJavaPort() { return javaPort; }
    public ChunkConverter getChunkConverter() { return chunkConverter; }
    public BlockTranslator getTranslator() { return translator; }
    public MappingStore getMappingStore() { return mappingStore; }

    /** Java 1.14.4 blockStateId → {bedrockId, meta} */
    public int[] getStateToBedrock(int stateId) {
        if (stateId < 0 || stateId >= stateCache.length) return new int[]{1, 0};
        return stateCache[stateId];
    }

    public void start() {
        updateMotd();
        raknet.start();
        System.out.println("[Bridge] 已启动：Bedrock UDP :" + bedrockPort
                + " 监听中 → Java " + javaHost + ":" + javaPort);
        System.out.println("[Bridge] " + translator.describe());
        System.out.println("[Bridge] Java 1.14.4 方块状态表: " + stateNames.length + " 条");
    }

    public void shutdown() {
        for (BedrockClient c : new ArrayList<>(clients.values())) c.close();
        raknet.shutdown();
    }

    public void sendToClient(String addr, byte[] frame) {
        raknet.sendPacket(addr, frame);
    }

    @Override
    public void onOpen(String addr) {
        System.out.println("[Bridge] RakNet 连接建立: " + addr);
    }

    @Override
    public void onPacket(String addr, byte[] payload) {
        BedrockClient c = clients.get(addr);
        if (c == null) {
            c = new BedrockClient(this, addr);
            clients.put(addr, c);
        }
        c.handlePacket(payload);
    }

    @Override
    public void onClose(String addr) {
        BedrockClient c = clients.remove(addr);
        if (c != null) {
            System.out.println("[Bridge] 客户端断开: " + addr + " (" + c.username() + ")");
            c.close();
        }
        updateMotd();
    }

    public void onClientLogin(BedrockClient c) {
        updateMotd();
    }

    public void onClientDisconnect(BedrockClient c) {
        clients.remove(c.addr(), c);
        updateMotd();
    }

    private void updateMotd() {
        List<String> names = new ArrayList<>();
        for (BedrockClient c : clients.values()) {
            if (c.isLoggedIn() && c.username() != null) names.add(c.username());
        }
        String motd = RakNet.formatMotd("Bridge 0.14<->1.14 [" + String.join(",", names) + "]",
                names.size(), 20, 123456789L);
        raknet.setMotd(motd);
    }
}
