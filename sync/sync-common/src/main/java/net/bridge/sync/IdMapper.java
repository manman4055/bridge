package net.bridge.sync;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Java 1.14 blockStateId ↔ Bedrock 0.14 (方块ID, meta) 与实体类型映射 */
public final class IdMapper {

    public static final class BlockMapping {
        public String java;
        public int bedrockId;
        public int meta;
    }

    private final int[] stateToBedrock;              // stateId -> (bedrockId<<4)|meta
    private final Map<Integer, Integer> bedrockToState = new HashMap<>();

    private static final Map<String, Integer> JAVA_TO_BEDROCK_ENTITY = new HashMap<>();
    private static final Map<Integer, String> BEDROCK_TO_JAVA_ENTITY = new HashMap<>();

    static {
        // Bedrock 0.14.3 (MCPE 0.14) 实体网络 ID，与 Nukkit 0.14.3 一致
        reg("minecraft:chicken", 10);
        reg("minecraft:cow", 11);
        reg("minecraft:pig", 12);
        reg("minecraft:sheep", 13);
        reg("minecraft:wolf", 14);
        reg("minecraft:rabbit", 18);
        reg("minecraft:ocelot", 22);
        reg("minecraft:zombie", 32);
        reg("minecraft:creeper", 33);
        reg("minecraft:skeleton", 34);
        reg("minecraft:spider", 35);
        reg("minecraft:zombie_pigman", 36);
        reg("minecraft:villager", 37);
        reg("minecraft:enderman", 38);
        reg("minecraft:silverfish", 39);
        reg("minecraft:slime", 41);
        reg("minecraft:zombie_villager", 42);
        reg("minecraft:blaze", 43);
        reg("minecraft:magma_cube", 44);
        reg("minecraft:ghast", 56);
        reg("minecraft:player", 63);
        reg("minecraft:item", 64);
        reg("minecraft:primed_tnt", 65);
        reg("minecraft:falling_block", 66);
        reg("minecraft:arrow", 80);
        reg("minecraft:snowball", 81);
        reg("minecraft:egg", 82);
        reg("minecraft:painting", 83);
        reg("minecraft:boat", 90);
        reg("minecraft:minecart", 84);
    }

    private static void reg(String java, int bedrock) {
        JAVA_TO_BEDROCK_ENTITY.put(java, bedrock);
        BEDROCK_TO_JAVA_ENTITY.putIfAbsent(bedrock, java);
    }

    public IdMapper() throws IOException {
        Gson gson = new Gson();
        List<String> stateNames;
        try (InputStream in = resource("/mappings/java114_states.json")) {
            stateNames = gson.fromJson(new InputStreamReader(in, StandardCharsets.UTF_8),
                    new TypeToken<List<String>>() {}.getType());
        }
        Map<String, BlockMapping> blocks;
        try (InputStream in = resource("/mappings/blocks.json")) {
            blocks = gson.fromJson(new InputStreamReader(in, StandardCharsets.UTF_8),
                    new TypeToken<Map<String, BlockMapping>>() {}.getType());
        }
        if (stateNames == null || blocks == null) throw new IOException("映射表缺失");
        stateToBedrock = new int[stateNames.size()];
        for (int i = 0; i < stateNames.size(); i++) {
            String name = stateNames.get(i);
            int packed;
            if (name == null || name.equals("air") || name.equals("cave_air") || name.equals("void_air")) {
                packed = 0;
            } else {
                BlockMapping m = blocks.get(name);
                if (m == null) packed = (1 << 4); // 兜底 stone
                else packed = (m.bedrockId << 4) | (m.meta & 0x0F);
            }
            stateToBedrock[i] = packed;
            int id = packed >> 4;
            int meta = packed & 0x0F;
            // 每个 (id,meta) 只保留首次出现的 stateId（即默认状态）
            bedrockToState.putIfAbsent(packed, i);
            if (meta != 0) bedrockToState.putIfAbsent(id << 4, i);
        }
    }

    private static InputStream resource(String path) throws IOException {
        InputStream in = IdMapper.class.getResourceAsStream(path);
        if (in == null) throw new IOException("找不到资源 " + path);
        return in;
    }

    public int stateCount() { return stateToBedrock.length; }

    /** Java 1.14 blockStateId → Bedrock (id,meta) */
    public int stateToBedrock(int stateId) {
        if (stateId < 0 || stateId >= stateToBedrock.length) return 1 << 4; // stone
        return stateToBedrock[stateId];
    }

    public int stateToBedrockId(int stateId) { return stateToBedrock(stateId) >> 4; }
    public int stateToBedrockMeta(int stateId) { return stateToBedrock(stateId) & 0x0F; }

    /** Bedrock (id,meta) → Java 1.14 blockStateId */
    public int bedrockToState(int bedrockId, int meta) {
        int key = (bedrockId << 4) | (meta & 0x0F);
        Integer s = bedrockToState.get(key);
        if (s == null) s = bedrockToState.get(bedrockId << 4);
        return s == null ? 1 : s; // 默认 stone
    }

    public static int javaEntityToBedrock(String javaType) {
        String key = javaType == null ? "" : javaType.toLowerCase();
        if (!key.startsWith("minecraft:")) key = "minecraft:" + key;
        return JAVA_TO_BEDROCK_ENTITY.getOrDefault(key, 12); // 未知实体降级为 pig
    }

    public static String bedrockEntityToJava(int bedrockId) {
        String s = BEDROCK_TO_JAVA_ENTITY.get(bedrockId);
        return s == null ? "minecraft:pig" : s;
    }
}
