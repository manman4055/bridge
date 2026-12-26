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

    /** 0.14 无映射的 1.14 方块中文名（挖掉时掉"旧贴图+新名字"物品） */
    private static final Map<String, String> UNKNOWN_NAMES = new HashMap<>();
    static {
        UNKNOWN_NAMES.put("acacia_sign", "金合欢木告示牌");
        UNKNOWN_NAMES.put("acacia_wall_sign", "金合欢木告示牌");
        UNKNOWN_NAMES.put("andesite_slab", "安山岩台阶");
        UNKNOWN_NAMES.put("andesite_stairs", "安山岩楼梯");
        UNKNOWN_NAMES.put("andesite_wall", "安山岩墙");
        UNKNOWN_NAMES.put("bamboo", "竹子");
        UNKNOWN_NAMES.put("bamboo_sapling", "竹笋");
        UNKNOWN_NAMES.put("barrel", "木桶");
        UNKNOWN_NAMES.put("bell", "钟");
        UNKNOWN_NAMES.put("birch_sign", "白桦木告示牌");
        UNKNOWN_NAMES.put("birch_wall_sign", "白桦木告示牌");
        UNKNOWN_NAMES.put("blast_furnace", "高炉");
        UNKNOWN_NAMES.put("brick_wall", "红砖墙");
        UNKNOWN_NAMES.put("campfire", "营火");
        UNKNOWN_NAMES.put("cartography_table", "制图台");
        UNKNOWN_NAMES.put("composter", "堆肥桶");
        UNKNOWN_NAMES.put("cornflower", "矢车菊");
        UNKNOWN_NAMES.put("cut_red_sandstone_slab", "切制红沙岩台阶");
        UNKNOWN_NAMES.put("cut_sandstone_slab", "切制沙岩台阶");
        UNKNOWN_NAMES.put("dark_oak_sign", "深色橡木告示牌");
        UNKNOWN_NAMES.put("dark_oak_wall_sign", "深色橡木告示牌");
        UNKNOWN_NAMES.put("dead_brain_coral", "死脑珊瑚");
        UNKNOWN_NAMES.put("dead_bubble_coral", "死气泡珊瑚");
        UNKNOWN_NAMES.put("dead_fire_coral", "死火珊瑚");
        UNKNOWN_NAMES.put("dead_horn_coral", "死角珊瑚");
        UNKNOWN_NAMES.put("dead_tube_coral", "死管珊瑚");
        UNKNOWN_NAMES.put("diorite_slab", "闪长岩台阶");
        UNKNOWN_NAMES.put("diorite_stairs", "闪长岩楼梯");
        UNKNOWN_NAMES.put("diorite_wall", "闪长岩墙");
        UNKNOWN_NAMES.put("end_stone_brick_slab", "末地石砖台阶");
        UNKNOWN_NAMES.put("end_stone_brick_stairs", "末地石砖楼梯");
        UNKNOWN_NAMES.put("end_stone_brick_wall", "末地石砖墙");
        UNKNOWN_NAMES.put("fletching_table", "制箭台");
        UNKNOWN_NAMES.put("granite_slab", "花岗岩台阶");
        UNKNOWN_NAMES.put("granite_stairs", "花岗岩楼梯");
        UNKNOWN_NAMES.put("granite_wall", "花岗岩墙");
        UNKNOWN_NAMES.put("grindstone", "砂轮");
        UNKNOWN_NAMES.put("jigsaw", "拼图方块");
        UNKNOWN_NAMES.put("jungle_sign", "丛林木告示牌");
        UNKNOWN_NAMES.put("jungle_wall_sign", "丛林木告示牌");
        UNKNOWN_NAMES.put("lantern", "灯笼");
        UNKNOWN_NAMES.put("lectern", "讲台");
        UNKNOWN_NAMES.put("lily_of_the_valley", "铃兰");
        UNKNOWN_NAMES.put("loom", "织布机");
        UNKNOWN_NAMES.put("mossy_cobblestone_slab", "苔石台阶");
        UNKNOWN_NAMES.put("mossy_cobblestone_stairs", "苔石楼梯");
        UNKNOWN_NAMES.put("mossy_stone_brick_slab", "苔石砖台阶");
        UNKNOWN_NAMES.put("mossy_stone_brick_stairs", "苔石砖楼梯");
        UNKNOWN_NAMES.put("mossy_stone_brick_wall", "苔石砖墙");
        UNKNOWN_NAMES.put("nether_brick_wall", "下界砖墙");
        UNKNOWN_NAMES.put("oak_sign", "橡木告示牌");
        UNKNOWN_NAMES.put("oak_wall_sign", "橡木告示牌");
        UNKNOWN_NAMES.put("polished_andesite_slab", "磨制安山岩台阶");
        UNKNOWN_NAMES.put("polished_andesite_stairs", "磨制安山岩楼梯");
        UNKNOWN_NAMES.put("polished_diorite_slab", "磨制闪长岩台阶");
        UNKNOWN_NAMES.put("polished_diorite_stairs", "磨制闪长岩楼梯");
        UNKNOWN_NAMES.put("polished_granite_slab", "磨制花岗岩台阶");
        UNKNOWN_NAMES.put("polished_granite_stairs", "磨制花岗岩楼梯");
        UNKNOWN_NAMES.put("potted_bamboo", "竹子盆栽");
        UNKNOWN_NAMES.put("potted_cornflower", "矢车菊盆栽");
        UNKNOWN_NAMES.put("potted_lily_of_the_valley", "铃兰盆栽");
        UNKNOWN_NAMES.put("potted_wither_rose", "凋零玫瑰盆栽");
        UNKNOWN_NAMES.put("prismarine_wall", "海晶石墙");
        UNKNOWN_NAMES.put("red_nether_brick_slab", "红下界砖台阶");
        UNKNOWN_NAMES.put("red_nether_brick_stairs", "红下界砖楼梯");
        UNKNOWN_NAMES.put("red_nether_brick_wall", "红下界砖墙");
        UNKNOWN_NAMES.put("red_sandstone_wall", "红沙岩墙");
        UNKNOWN_NAMES.put("sandstone_wall", "沙岩墙");
        UNKNOWN_NAMES.put("scaffolding", "脚手架");
        UNKNOWN_NAMES.put("smithing_table", "锻造台");
        UNKNOWN_NAMES.put("smoker", "烟熏炉");
        UNKNOWN_NAMES.put("smooth_quartz_slab", "平滑石英台阶");
        UNKNOWN_NAMES.put("smooth_quartz_stairs", "平滑石英楼梯");
        UNKNOWN_NAMES.put("smooth_red_sandstone_slab", "平滑红沙岩台阶");
        UNKNOWN_NAMES.put("smooth_red_sandstone_stairs", "平滑红沙岩楼梯");
        UNKNOWN_NAMES.put("smooth_sandstone_slab", "平滑沙岩台阶");
        UNKNOWN_NAMES.put("smooth_sandstone_stairs", "平滑沙岩楼梯");
        UNKNOWN_NAMES.put("smooth_stone_slab", "平滑石台阶");
        UNKNOWN_NAMES.put("spruce_sign", "云杉木告示牌");
        UNKNOWN_NAMES.put("spruce_wall_sign", "云杉木告示牌");
        UNKNOWN_NAMES.put("stone_brick_wall", "石砖墙");
        UNKNOWN_NAMES.put("stone_stairs", "石楼梯");
        UNKNOWN_NAMES.put("stonecutter", "切石机");
        UNKNOWN_NAMES.put("sweet_berry_bush", "甜浆果丛");
        UNKNOWN_NAMES.put("wither_rose", "凋零玫瑰");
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
        unknownStates = new boolean[stateNames.size()];
        stateNameList = stateNames.toArray(new String[0]);
        for (int i = 0; i < stateNames.size(); i++) {
            String name = stateNames.get(i);
            int packed;
            if (name == null || name.equals("air") || name.equals("cave_air") || name.equals("void_air")) {
                packed = 0;
            } else {
                BlockMapping m = blocks.get(name);
                if (m == null) {
                    packed = (1 << 4); // 兜底 stone
                    unknownStates[i] = true; // 0.14 无映射的新版本方块
                } else packed = (m.bedrockId << 4) | (m.meta & 0x0F);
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

    private boolean[] unknownStates;
    private String[] stateNameList;

    /** 该 1.14 方块状态在 0.14 无映射（基岩端显示为兜底贴图） */
    public boolean isUnknownState(int stateId) {
        return stateId >= 0 && stateId < unknownStates.length && unknownStates[stateId];
    }

    /** 无映射方块的中文名；查不到时返回原名 */
    public String unknownName(int stateId) {
        if (stateId < 0 || stateId >= stateNameList.length) return "未知方块";
        String n = stateNameList[stateId];
        if (n == null) return "未知方块";
        String cn = UNKNOWN_NAMES.get(n);
        return cn != null ? cn : n;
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
