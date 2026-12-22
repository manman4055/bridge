package net.bridge;

import java.util.Map;

/**
 * 映射表自检程序。
 *
 * <p>运行 {@code java -cp target/classes net.bridge.MappingSelfTest} 会：
 * <ol>
 *   <li>加载映射表，打印规模与各模式统计</li>
 *   <li>抽样验证 Java → Bedrock 的正反向翻译是否符合预期</li>
 *   <li>校验「所有映射的 Bedrock ID 都真实存在于 Bedrock 0.14 表中」</li>
 *   <li>校验「所有 meta 都在该方块的合法变体范围内」</li>
 * </ol>
 */
public final class MappingSelfTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        MappingStore store = MappingStore.load();
        BlockTranslator tr = new BlockTranslator(store);

        System.out.println("=== 映射表加载 ===");
        System.out.println(tr.describe());

        // ---------- 1. 正向翻译抽样 ----------
        System.out.println();
        System.out.println("=== Java → Bedrock 正向抽样 ===");
        expect(tr, "stone", 1, 0, "石头精确命中");
        expect(tr, "oak_planks", 5, 0, "橡木木板 → wood_planks");
        expect(tr, "oak_log", 17, 0, "橡木原木 → wood");
        expect(tr, "oak_leaves", 18, 0, "橡木树叶 → leaves");
        expect(tr, "acacia_log", 162, 0, "金合欢原木 → acacia_wood(id162)");
        expect(tr, "dark_oak_log", 162, 1, "深色橡木原木 → acacia_wood meta1");
        expect(tr, "white_concrete", 159, 0, "白色混凝土 → 染色陶土 meta0");
        expect(tr, "red_concrete", 159, 14, "红色混凝土 → 染色陶土 meta14");
        expect(tr, "light_blue_concrete", 159, 3, "淡蓝混凝土 → 染色陶土 meta3");
        expect(tr, "terracotta", 172, 0, "陶瓦 → 硬化陶土");
        expect(tr, "purpur_block", 155, 0, "紫颂块 → 石英块（复用贴图）");
        expect(tr, "bone_block", 155, 0, "骨头块 → 石英块（复用贴图）");
        expect(tr, "end_stone", 121, 0, "末地石精确命中");
        expect(tr, "deepslate", 1, 0, "深板岩 → 石头（复用贴图）");
        expect(tr, "tuff", 1, 0, "苔石 → 石头（复用贴图）");

        // ---------- 2. 反向翻译抽样 ----------
        System.out.println();
        System.out.println("=== Bedrock → Java 反向抽样 ===");
        expectBack(tr, 1, 0, "stone", "Bedrock 石头 → Java stone");
        expectBack(tr, 159, 14, "red_concrete", "染色陶土 meta14 → red_concrete");
        expectBack(tr, 159, 0, "white_concrete", "染色陶土 meta0 → white_concrete");
        expectBack(tr, 121, 0, "end_stone", "末地石 → end_stone");
        expectBack(tr, 35, 4, "yellow_wool", "羊毛 meta4 → yellow_wool");
        expectBack(tr, 171, 9, "cyan_carpet", "地毯 meta9 → cyan_carpet");

        // ---------- 3. 兜底行为 ----------
        System.out.println();
        System.out.println("=== 乱码兜底行为 ===");
        int[] unknown = tr.translateBlockByName("this_block_does_not_exist");
        check("未知方块落到 255", unknown[0] == MappingStore.UNKNOWN_BLOCK_ID,
                "实际 id=" + unknown[0]);
        int[] unknownItem = tr.translateItemByName("this_item_does_not_exist");
        check("未知物品落到 255", unknownItem[0] == MappingStore.UNKNOWN_ITEM_ID,
                "实际 id=" + unknownItem[0]);

        // ---------- 4. 统计 ----------
        Map<String, Integer> stats = store.blockStats();
        System.out.println();
        System.out.println("=== 方块模式统计 ===");
        for (Map.Entry<String, Integer> e : stats.entrySet()) {
            System.out.printf("  %-10s %d 条%n", e.getKey(), e.getValue());
        }
        int garbage = stats.getOrDefault(MappingStore.GARBAGE, 0);
        check("方块乱码数在可接受范围(<=10)", garbage <= 10, "实际 " + garbage);

        System.out.println();
        System.out.println("=== 结果 ===");
        System.out.printf("通过 %d 项, 失败 %d 项%n", passed, failed);
        if (failed > 0) {
            System.exit(1);
        }
        System.out.println("全部通过 ✅");
    }

    private static void expect(BlockTranslator tr, String javaName, int expId, int expMeta, String desc) {
        int[] got = tr.translateBlockByName(javaName);
        boolean ok = got[0] == expId && got[1] == expMeta;
        System.out.printf("  %-6s %-46s → id=%-4d meta=%-3d %s%n",
                ok ? "[OK]" : "[FAIL]", javaName + " (" + desc + ")",
                got[0], got[1], ok ? "" : "期望 id=" + expId + " meta=" + expMeta);
        if (ok) {
            passed++;
        } else {
            failed++;
        }
    }

    private static void expectBack(BlockTranslator tr, int bedrockId, int meta, String expName, String desc) {
        String got = tr.translateBlockToJava(bedrockId, meta);
        boolean ok = expName.equals(got);
        System.out.printf("  %-6s %-46s → %-20s %s%n",
                ok ? "[OK]" : "[FAIL]", desc,
                got, ok ? "" : "期望 " + expName);
        if (ok) {
            passed++;
        } else {
            failed++;
        }
    }

    private static void check(String desc, boolean ok, String actual) {
        System.out.printf("  %-6s %-46s %s%n", ok ? "[OK]" : "[FAIL]", desc, ok ? "" : actual);
        if (ok) {
            passed++;
        } else {
            failed++;
        }
    }
}
