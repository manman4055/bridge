package net.bridge;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 方块 / 物品映射表运行时加载器。
 *
 * <p>数据由 {@code tools/gen_mappings.py} 生成，随 jar 打包在 {@code /mappings/} 下。
 *
 * <p>映射语义（对应「0.14 没有的东西在 Java 版有就先复用旧贴图，实在没有才乱码」）：
 * <ul>
 *   <li>{@code EXACT}     —— Java 方块在 Bedrock 0.14.3 里有同名同 ID，1:1 直通</li>
 *   <li>{@code DOWNGRADE} —— Bedrock 0.14.3 没有该方块，映射到外观最接近的旧方块 + meta</li>
 *   <li>{@code GARBAGE}   —— 实在无替代，落到 {@link #UNKNOWN_BLOCK_ID}，客户端渲染紫黑乱码</li>
 * </ul>
 *
 * <p>类线程安全：映射表在构造时一次性载入，之后只读。
 */
public final class MappingStore {

    /** Bedrock 客户端遇到不认识的方块 ID 时渲染成紫黑乱码方块 */
    public static final int UNKNOWN_BLOCK_ID = 255;
    public static final int UNKNOWN_ITEM_ID = 255;

    /** 映射模式：精确命中 */
    public static final String EXACT = "EXACT";
    /** 映射模式：降级替代（复用旧方块贴图） */
    public static final String DOWNGRADE = "DOWNGRADE";
    /** 映射模式：乱码兜底 */
    public static final String GARBAGE = "GARBAGE";

    /** 单条方块映射 */
    public static final class BlockMapping {
        public String java;
        public int javaId;
        public int bedrockId;
        public int meta;
        public String mode;
        public String note;
    }

    /** 单条物品映射（结构同方块） */
    public static final class ItemMapping {
        public String java;
        public int javaId;
        public int bedrockId;
        public int meta;
        public String mode;
        public String note;
    }

    /** 兜底规则：Java 1.14 清单之外的方块（如 1.17 的深板岩/苔石）→ Bedrock 方块 */
    public static final class FallbackRule {
        public String bedrock;
        public int id;
        public int meta;
    }

    private final Map<String, BlockMapping> blocks;
    private final Map<String, ItemMapping> items;
    private final Map<String, FallbackRule> fallbacks;

    private MappingStore(Map<String, BlockMapping> blocks,
                         Map<String, ItemMapping> items,
                         Map<String, FallbackRule> fallbacks) {
        this.blocks = Collections.unmodifiableMap(blocks);
        this.items = Collections.unmodifiableMap(items);
        this.fallbacks = Collections.unmodifiableMap(fallbacks);
    }

    /** 从 classpath 加载映射表 */
    public static MappingStore load() throws IOException {
        Gson gson = new Gson();
        Map<String, BlockMapping> blocks = new HashMap<>();
        Map<String, ItemMapping> items = new HashMap<>();
        try (InputStream in = MappingStore.class.getResourceAsStream("/mappings/blocks.json")) {
            if (in == null) {
                throw new IOException("找不到 /mappings/blocks.json —— 映射表未打包进 jar");
            }
            try (Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                Map<String, BlockMapping> m =
                        gson.fromJson(r, new TypeToken<Map<String, BlockMapping>>() {}.getType());
                if (m != null) {
                    blocks.putAll(m);
                }
            }
        }
        try (InputStream in = MappingStore.class.getResourceAsStream("/mappings/items.json")) {
            if (in == null) {
                throw new IOException("找不到 /mappings/items.json —— 映射表未打包进 jar");
            }
            try (Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                Map<String, ItemMapping> m =
                        gson.fromJson(r, new TypeToken<Map<String, ItemMapping>>() {}.getType());
                if (m != null) {
                    items.putAll(m);
                }
            }
        }
        return new MappingStore(blocks, items, loadFallbacks(gson));
    }

    /** 加载兜底规则表（缺失时返回空表，不影响主流程） */
    private static Map<String, FallbackRule> loadFallbacks(Gson gson) {
        Map<String, FallbackRule> out = new HashMap<>();
        try (InputStream in = MappingStore.class.getResourceAsStream("/mappings/fallback.json")) {
            if (in == null) {
                return out;
            }
            try (Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                Map<String, FallbackRule> m =
                        gson.fromJson(r, new TypeToken<Map<String, FallbackRule>>() {}.getType());
                if (m != null) {
                    out.putAll(m);
                }
            }
        } catch (IOException ignored) {
            // 兜底表是可选的，缺失不影响精确映射
        }
        return out;
    }

    /**
     * 查 Java 方块名对应的 Bedrock 方块。
     *
     * @param javaName Java 侧的方块名（不含 {@code minecraft:} 前缀）
     * @return 映射结果；查不到时返回乱码兜底（ID 255）
     */
    public BlockMapping block(String javaName) {
        BlockMapping m = blocks.get(javaName);
        if (m != null) {
            return m;
        }
        // 兜底：Java 1.14 清单之外的方块（1.17+ 的深板岩/苔石等）也有替代贴图
        FallbackRule fb = fallbacks.get(javaName);
        if (fb != null) {
            BlockMapping r = new BlockMapping();
            r.java = javaName;
            r.bedrockId = fb.id;
            r.meta = fb.meta;
            r.mode = DOWNGRADE;
            r.note = "兜底规则 → " + fb.bedrock + " meta=" + fb.meta;
            return r;
        }
        BlockMapping fallback = new BlockMapping();
        fallback.java = javaName;
        fallback.bedrockId = UNKNOWN_BLOCK_ID;
        fallback.meta = 0;
        fallback.mode = GARBAGE;
        fallback.note = "映射表中不存在该方块 → 乱码兜底";
        return fallback;
    }

    /** 查 Java 物品名对应的 Bedrock 物品；查不到时返回乱码兜底 */
    public ItemMapping item(String javaName) {
        ItemMapping m = items.get(javaName);
        if (m != null) {
            return m;
        }
        ItemMapping fallback = new ItemMapping();
        fallback.java = javaName;
        fallback.bedrockId = UNKNOWN_ITEM_ID;
        fallback.meta = 0;
        fallback.mode = GARBAGE;
        fallback.note = "映射表中不存在该物品 → 乱码兜底";
        return fallback;
    }

    /** 直接按 Java 数字方块 ID 查（Java 1.13+ 数字 ID 唯一，代理层优先用这个） */
    public BlockMapping blockByJavaId(int javaId) {
        for (BlockMapping m : blocks.values()) {
            if (m.javaId == javaId) {
                return m;
            }
        }
        BlockMapping fallback = new BlockMapping();
        fallback.javaId = javaId;
        fallback.bedrockId = UNKNOWN_BLOCK_ID;
        fallback.mode = GARBAGE;
        fallback.note = "未知 Java 方块 ID " + javaId;
        return fallback;
    }

    /** 所有方块映射的 Java 名（供反向索引构建用） */
    public java.util.Set<String> blockNames() {
        return blocks.keySet();
    }

    /** 所有物品映射的 Java 名 */
    public java.util.Set<String> itemNames() {
        return items.keySet();
    }

    public int blockCount() {
        return blocks.size();
    }

    public int itemCount() {
        return items.size();
    }

    /** 统计各模式的方块数量，便于启动日志 */
    public Map<String, Integer> blockStats() {
        Map<String, Integer> stats = new HashMap<>();
        for (BlockMapping m : blocks.values()) {
            stats.merge(m.mode, 1, Integer::sum);
        }
        return stats;
    }
}
