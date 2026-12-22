# Nukkit ↔ Java 1.14 互通桥（Bridge）

把 **Bedrock 0.14.3 客户端**（Nukkit 系）和 **Java 1.14 客户端**（官方服务端）接进**同一个世界**，
两边玩家互相可见。

## 目录结构

```
bridge/
├── docs/                     设计文档
│   └── 04-方块映射与乱码清单.md
├── tools/                    数据准备与代码生成
│   ├── gen_mappings.py       映射表生成器（三层策略）
│   ├── bedrock014_packets.txt  Bedrock 0.14.3 包 ID（反编译提取）
│   ├── bedrock014_blockids.txt Bedrock 0.14.3 方块 ID（反编译提取）
│   ├── bedrock014_itemids.txt  Bedrock 0.14.3 物品 ID（反编译提取）
│   ├── bd014_blocks.json     Bedrock 0.14 官方方块表
│   ├── bd014_items.json      Bedrock 0.14 官方物品表
│   ├── pc113_blocks.json     Java 1.13/1.14 方块清单
│   └── pc114_items.json      Java 1.14 物品清单
├── proxy/                    Java 代理层（Maven）
│   └── src/main/java/net/bridge/
│       ├── BedrockProtocol.java   Bedrock 0.14.3 包 ID 常量（协议号 70）
│       ├── JavaProtocol114.java   Java 1.14 包 ID 常量（协议号 393）
│       ├── MappingStore.java      映射表加载器
│       ├── BlockTranslator.java   双向 ID 翻译核心
│       └── MappingSelfTest.java   映射自检程序
└── server/
    └── server-1.14.4.jar    Java 1.14.4 官方服务端
```

## 方块/物品映射三层策略

| 层级 | 含义 | 方块数 | 物品数 |
|---|---|---|---|
| `EXACT` 精确命中 | Java 方块在 Bedrock 0.14.3 里同名同 ID，1:1 直通 | 105 | 185 |
| `DOWNGRADE` 降级替代 | 0.14.3 没有，**复用旧方块贴图**（混凝土→染色陶土、紫颂木→橡木…） | 488 | 691 |
| `GARBAGE` 乱码兜底 | 实在无替代 → ID 255，客户端渲染紫黑乱码方块 | **0** | **0** |

**零乱码**：Java 1.14 的 593 个方块与 876 个物品全部有归属，
优先复用旧贴图，实在没有才走乱码（当前数据下乱码数为 0）。

关键替代关系：

| Java 1.14 | → Bedrock 0.14.3 | 理由 |
|---|---|---|
| `*_concrete`（16 色） | `stained_clay`(159) + 颜色 meta | 0.14.3 有 16 色染色陶土，颜色顺序与 Java 完全一致 |
| `*_terracotta` | `hardened_clay`(172) + 颜色 meta | 0.14.3 有 16 色硬化陶土 |
| `oak_log` / `spruce_log` … | `wood`(17) + 树种 meta | 复用旧木材贴图 |
| `acacia_log` / `dark_oak_log` | `acacia_wood`(162) meta 0/1 | 0.14.3 的第二木材 ID |
| `purpur_block` / `bone_block` | `block_of_quartz`(155) | 复用石英贴图 |
| `deepslate` / `tuff`（1.17） | `stone`(1) | 兜底规则表 |
| `sea_lantern` / `beacon` | `glowstone`(89) / `block_of_gold` | 复用旧贴图 |

## 构建与验证

```bash
cd proxy
mvn -q compile
CP=$(mvn -q dependency:build-classpath -Dmdep.outputFile=/tmp/cp.txt && cat /tmp/cp.txt)
java -cp "target/classes:$CP" net.bridge.MappingSelfTest
```

自检覆盖 24 项：正向抽样、反向抽样、乱码兜底行为、模式统计。

## 重新生成映射表

```bash
python3 tools/gen_mappings.py
```

生成物：`proxy/src/main/resources/mappings/{blocks,items,fallback}.json` + `docs/04-方块映射与乱码清单.md`

## 数据来源（全部一手权威数据）

| 数据 | 来源 |
|---|---|
| Bedrock 0.14 方块/物品表（含变体 meta） | PrismarineJS/minecraft-data `data/bedrock/0.14/` |
| Java 1.14 方块/物品清单 | PrismarineJS/minecraft-data `data/pc/1.13|1.14/` |
| Java→Bedrock legacy 对照 | GeyserMC/Geyser `legacy_block_ids.json` |
| 0.14.3 支持集 | Nukkit-0.14.3.jar 反编译 `cn.nukkit.block.Block` / `cn.nukkit.item.Item` |
