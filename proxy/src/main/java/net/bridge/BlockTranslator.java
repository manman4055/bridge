package net.bridge;

/**
 * Java 1.14 ↔ Bedrock 0.14.3 的方块 / 物品 ID 双向转换器。
 *
 * <p>代理层拿到 Java 服务端发来的方块状态时：
 * <ol>
 *   <li>用 Java 的数字方块 ID（或方块名）查 {@link MappingStore}</li>
 *   <li>得到 Bedrock 的方块 ID + meta</li>
 *   <li>填进 Bedrock 的 AddBlock / UpdateBlock 包发给 0.14.3 客户端</li>
 * </ol>
 *
 * <p>反方向（Bedrock 客户端放置方块 → Java 服务端）走同一张表的反向索引。
 *
 * <p>设计要点：
 * <ul>
 *   <li><b>反向索引冲突处理</b>：多个 Java 方块会降级到同一个 Bedrock 方块
 *       （比如 16 种混凝土都落到染色陶土）。反向时优先选"精确命中"的那个，
 *       没有精确命中才选降级项，保证 Java 侧尽量还原成原方块。</li>
 *   <li><b>乱码兜底</b>：Bedrock 侧遇到 ID 255 时客户端会渲染紫黑乱码方块，
 *       既不崩也不会因为当空气被穿过。</li>
 * </ul>
 */
public final class BlockTranslator {

    private final MappingStore store;

    /** Bedrock 方块 ID → 该 ID 对应的 Java 方块名（反向索引，保留精确命中的优先项） */
    private final java.util.Map<Integer, String> bedrockToJava = new java.util.HashMap<>();
    /** Bedrock 物品 ID → 该 ID 对应的 Java 物品名 */
    private final java.util.Map<Integer, String> bedrockToJavaItem = new java.util.HashMap<>();
    /** Java 数字方块 ID → 方块名 */
    private final java.util.Map<Integer, String> javaIdToName = new java.util.HashMap<>();

    public BlockTranslator(MappingStore store) {
        this.store = store;
        buildReverseIndexes();
    }

    private void buildReverseIndexes() {
        for (String name : store.blockNames()) {
            MappingStore.BlockMapping m = store.block(name);
            if (m.bedrockId == MappingStore.UNKNOWN_BLOCK_ID) {
                continue;
            }
            javaIdToName.put(m.javaId, name);
            // 精确命中优先占用反向槽位；降级项只在空位时填
            String cur = bedrockToJava.get(m.bedrockId);
            if (cur == null) {
                bedrockToJava.put(m.bedrockId, name);
            } else {
                MappingStore.BlockMapping existing = store.block(cur);
                if (MappingStore.EXACT.equals(existing.mode)
                        && !MappingStore.EXACT.equals(m.mode)) {
                    // 保留精确命中
                } else if (MappingStore.EXACT.equals(m.mode)) {
                    bedrockToJava.put(m.bedrockId, name);
                }
            }
        }
        for (String name : store.itemNames()) {
            MappingStore.ItemMapping m = store.item(name);
            if (m.bedrockId == MappingStore.UNKNOWN_ITEM_ID) {
                continue;
            }
            String cur = bedrockToJavaItem.get(m.bedrockId);
            if (cur == null) {
                bedrockToJavaItem.put(m.bedrockId, name);
            } else {
                MappingStore.ItemMapping existing = store.item(cur);
                if (MappingStore.EXACT.equals(m.mode)
                        && !MappingStore.EXACT.equals(existing.mode)) {
                    bedrockToJavaItem.put(m.bedrockId, name);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Java → Bedrock
    // ------------------------------------------------------------------

    /** 按 Java 方块名翻译成 Bedrock 方块 ID + meta */
    public int[] translateBlockByName(String javaName) {
        MappingStore.BlockMapping m = store.block(javaName);
        return new int[]{m.bedrockId, m.meta};
    }

    /** 按 Java 数字方块 ID 翻译成 Bedrock 方块 ID + meta */
    public int[] translateBlockByJavaId(int javaId) {
        MappingStore.BlockMapping m = store.blockByJavaId(javaId);
        return new int[]{m.bedrockId, m.meta};
    }

    /** 按 Java 物品名翻译成 Bedrock 物品 ID + meta */
    public int[] translateItemByName(String javaName) {
        MappingStore.ItemMapping m = store.item(javaName);
        return new int[]{m.bedrockId, m.meta};
    }

    // ------------------------------------------------------------------
    // Bedrock → Java
    // ------------------------------------------------------------------

    /**
     * Bedrock 方块 ID 反查 Java 方块名。
     *
     * <p>Bedrock 侧只有 ID + meta，meta 决定具体变体（例如染色陶土的 16 种颜色）。
     * 这里返回 Java 1.14 的"方块名"（如 {@code white_concrete}）。
     *
     * @param bedrockId Bedrock 方块 ID
     * @param meta      Bedrock 方块 meta
     * @return Java 方块名；查不到返回 {@code null}
     */
    public String translateBlockToJava(int bedrockId, int meta) {
        String base = bedrockToJava.get(bedrockId);
        if (base == null) {
            return null;
        }
        // meta 变体（染色陶土 / 羊毛 / 地毯 / 玻璃）需要按颜色还原成 Java 的 xxx_xxx 名
        String colored = resolveColoredVariant(bedrockId, meta);
        return colored != null ? colored : base;
    }

    /**
     * 把 Bedrock 的「家族方块 + 颜色 meta」还原成 Java 的「颜色方块名」。
     *
     * <p>例：Bedrock id=159（染色陶土）meta=14 → {@code red_concrete}。
     */
    private String resolveColoredVariant(int bedrockId, int meta) {
        String fam = coloredFamilyOf(bedrockId);
        if (fam == null || meta < 0 || meta > 15) {
            return null;
        }
        String[] colors = {
                "white", "orange", "magenta", "light_blue", "yellow",
                "lime", "pink", "gray", "light_gray", "cyan",
                "purple", "blue", "brown", "green", "red", "black"
        };
        String candidate = colors[meta] + "_" + fam;
        // 只有当映射表里确实存在这个 Java 名时才返回，避免凭空造名
        String mapped = bedrockToJava.get(bedrockId);
        if (mapped != null) {
            MappingStore.BlockMapping m = store.block(candidate);
            if (m.bedrockId == bedrockId) {
                return candidate;
            }
        }
        return null;
    }

    /** Bedrock 方块 ID → 对应的 Java 颜色族名（null 表示不是颜色族） */
    private String coloredFamilyOf(int bedrockId) {
        switch (bedrockId) {
            case 159: // stained_clay（0.14.3 混凝土的落点）
            case 172: // hardened_clay（0.14.3 陶瓦的落点）
                return "concrete";
            case 35:  // wool
                return "wool";
            case 171: // carpet
                return "carpet";
            case 20:  // glass（染色玻璃）
                return "stained_glass";
            default:
                return null;
        }
    }

    /** Bedrock 物品 ID 反查 Java 物品名；查不到返回 {@code null} */
    public String translateItemToJava(int bedrockId) {
        return bedrockToJavaItem.get(bedrockId);
    }

    /** 代理层启动日志用：映射表规模与各模式统计 */
    public String describe() {
        return String.format(
                "映射表: 方块 %d 条, 物品 %d 条, 方块模式统计 %s",
                store.blockCount(), store.itemCount(), store.blockStats());
    }
}
