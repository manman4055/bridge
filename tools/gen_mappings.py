#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成 Java 1.14 ↔ Bedrock 0.14.3 的方块 / 物品映射表。

三层策略（对应需求「0.14 没有的东西，Java 版有就复用旧方块贴图，实在没有才乱码」）：

  1. EXACT    精确命中 —— Java 方块在 Bedrock 0.14.3 里有同名同 ID，直接用
  2. DOWNGRADE 降级替代 —— Bedrock 0.14.3 没有该方块，映射到 0.14.3 里
               存在的、外观最接近的方块（复用它的贴图）。例：
                 紫颂木 → 橡木 / 紫颂树叶 → 橡树叶
                 混凝土 → 染色陶土（16 色一一对应）
                 末地石 → 白羊毛（0.14.3 其实有末地石 121，无需降级）
  3. GARBAGE  乱码兜底 —— 实在找不到任何可替代方块时，映射到
               UNKNOWN_BLOCK_ID(255)，Bedrock 客户端渲染成紫黑乱码方块，
               既不崩也不会当空气穿墙。

数据来源（全部为权威一手数据）：
  tools/bd014_blocks.json      Bedrock 0.14 客户端官方方块表（PrismarineJS/minecraft-data）
  tools/bd014_items.json       Bedrock 0.14 客户端官方物品表
  tools/bedrock014_blockids.txt  Nukkit 0.14.3 的 Block ID 常量（反编译提取）
  tools/bedrock014_itemids.txt   Nukkit 0.14.3 的 Item ID 常量
  /tmp/legacy_block_ids.json   Geyser 官方 legacy 方块对照表（Java 名 → Bedrock legacy ID）
  tools/pc113_blocks.json      Java 1.13/1.14 方块清单

输出：
  proxy/src/net/bridge/mappings/blocks.json
  proxy/src/net/bridge/mappings/items.json
  docs/04-方块映射与乱码清单.md
"""

import json
import os
import re
import sys
from collections import OrderedDict, defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOOLS = os.path.join(ROOT, "tools")
# 输出到 Maven 标准资源目录（打包进 jar 的 /mappings/）
OUT_DIR = os.path.join(ROOT, "proxy", "src", "main", "resources", "mappings")
DOC_DIR = os.path.join(ROOT, "docs")

UNKNOWN_BLOCK_ID = 255
UNKNOWN_ITEM_ID = 255

# Bedrock 0.14.3 客户端不认识的方块 → 渲染成紫黑乱码
GARBAGE = "GARBAGE"
# 复用旧方块贴图
DOWNGRADE = "DOWNGRADE"
EXACT = "EXACT"

# ---------------------------------------------------------------------------
# Java 1.12 旧名 → 1.13 新名归一化（Geyser legacy 表用的是旧名）
#   值：(新名, meta)  meta 为 None 表示该家族在 Bedrock 0.14 里无变体
# ---------------------------------------------------------------------------
WOOD_TYPES = ["oak", "spruce", "birch", "jungle", "acacia", "dark_oak"]

# Bedrock 0.14 中「木板家族」的 meta 顺序：oak, spruce, birch, jungle, acacia, dark_oak
# 「原木家族」meta：oak, spruce, birch, jungle, acacia, dark_oak（其中 acacia/dark_oak 走 log2=162）
# 「树叶家族」meta：oak, spruce, birch, jungle, acacia, dark_oak（后两者走 leaves2=161）

def _wood_family():
    out = {}
    for i, w in enumerate(WOOD_TYPES):
        out["%s_planks" % w] = ("wood_planks", i)
        out["%s_wood" % w] = ("log", i)
        out["stripped_%s_wood" % w] = ("log", i)
        out["%s_log" % w] = ("log", i)
        out["stripped_%s_log" % w] = ("log", i)
        # acacia / dark_oak 在 Bedrock 0.14 走独立 ID（leaves2=161 / log2=162）
        if w in ("acacia", "dark_oak"):
            out["%s_leaves" % w] = ("acacia_leaves", 0 if w == "acacia" else 1)
            out["%s_log" % w] = ("acacia_wood", 0 if w == "acacia" else 1)
            out["%s_wood" % w] = ("acacia_wood", 0 if w == "acacia" else 1)
            out["stripped_%s_log" % w] = ("acacia_wood", 0 if w == "acacia" else 1)
            out["stripped_%s_wood" % w] = ("acacia_wood", 0 if w == "acacia" else 1)
        else:
            out["%s_leaves" % w] = ("leaves", i)
        out["%s_sapling" % w] = ("sapling", i)
        out["%s_wooden_stairs" % w] = ("wooden_stairs", i)
        out["%s_wooden_slab" % w] = ("stone_slab", 2)
        out["%s_door" % w] = ("wooden_door", i)
        out["%s_trapdoor" % w] = ("trapdoor", i)
        out["%s_pressure_plate" % w] = ("wooden_pressure_plate", i)
        out["%s_button" % w] = ("wooden_button", i)
        out["%s_fence_gate" % w] = ("fence_gate", i)
        out["%s_sign" % w] = ("standing_sign", i)
        out["%s_wall_sign" % w] = ("wall_sign", i)
    return out

WOOD_FAMILY = _wood_family()

# ---------------------------------------------------------------------------
# Java 1.12 旧名 → 1.13 新名（同义改名）
# ---------------------------------------------------------------------------
LEGACY_RENAME = {
    "grass_block": ("grass", None),
    "planks": ("wood_planks", None),
    "log": ("log", None),
    "leaves": ("leaves", None),
    "sapling": ("sapling", None),
    "wool": ("white_wool", None),
    "bed": ("red_bed", None),
    "golden_rail": ("powered_rail", None),
    "detector_rail": ("detector_rail", None),
    "web": ("cobweb", None),
    "tallgrass": ("short_grass", None),
    "deadbush": ("dead_bush", None),
    "wool": ("white_wool", None),
    "gold_ore": ("gold_ore", None),
    "iron_ore": ("iron_ore", None),
    "coal_ore": ("coal_ore", None),
    "noteblock": ("note_block", None),
    "lit_pumpkin": ("jack_o_lantern", None),
    "skull": ("skeleton_skull", None),
    "trapped_chest": ("trapped_chest", None),
    "golden_apple": ("golden_apple", None),
    "flower_pot": ("flower_pot", None),
    "lit_redstone_torch": ("redstone_torch", None),
    "unpowered_repeater": ("repeater", None),
    "powered_repeater": ("repeater", None),
    "unlit_redstone_torch": ("redstone_torch", None),
    "mob_spawner": ("spawner", None),
    "monster_egg": ("infested_stone", None),
    "stonebrick": ("stone_bricks", None),
    "brick_block": ("bricks", None),
    "mycelium": ("mycelium", None),
    "nether_brick": ("nether_bricks", None),
    "enchantment_table": ("enchanting_table", None),
    "brewing_stand": ("brewing_stand", None),
    "cauldron": ("cauldron", None),
    "end_portal_frame": ("end_portal_frame", None),
    "lit_redstone_lamp": ("redstone_lamp", None),
    "double_wooden_slab": ("oak_slab", None),
    "wooden_slab": ("oak_slab", None),
    "stone_slab": ("stone_slab", None),
    "stone_stairs": ("stone_stairs", None),
    "smooth_stone": ("smooth_stone", None),
    "quartz_block": ("quartz_block", None),
    "hay_block": ("hay_block", None),
    "standing_sign": ("oak_sign", None),
    "wall_sign": ("oak_wall_sign", None),
    "daylight_detector": ("daylight_detector", None),
    "crafting_table": ("crafting_table", None),
    "melon_block": ("melon", None),
    "pumpkin_stem": ("carved_pumpkin", None),
    "melon_stem": ("melon_stem", None),
    "double_plant": ("sunflower", None),
    "unpowered_comparator": ("comparator", None),
    "powered_comparator": ("comparator", None),
    "light_weighted_pressure_plate": ("light_weighted_pressure_plate", None),
    "heavy_weighted_pressure_plate": ("heavy_weighted_pressure_plate", None),
    "unlit_redstone_torch": ("redstone_torch", None),
    "lit_redstone_torch": ("redstone_torch", None),
    "stone_button": ("stone_button", None),
    "cocoa": ("cocoa", None),
    "nether_wart": ("nether_wart", None),
    "dragon_egg": ("dragon_egg", None),
    "jukebox": ("jukebox", None),
    "tripwire_hook": ("tripwire_hook", None),
    "dropper": ("dropper", None),
    "piston_arm_collision": ("piston", None),
    "element_0": ("air", None),
}

# ---------------------------------------------------------------------------
# Java 1.14 颜色名 → Bedrock 颜色 meta（0.14.3 与 Java 的染色顺序完全一致）
# ---------------------------------------------------------------------------
COLOR_META = {
    "white": 0, "orange": 1, "magenta": 2, "light_blue": 3, "yellow": 4,
    "lime": 5, "pink": 6, "gray": 7, "light_gray": 8, "cyan": 9,
    "purple": 10, "blue": 11, "brown": 12, "green": 13, "red": 14, "black": 15,
}

# ---------------------------------------------------------------------------
# 最后一层：0.14.3 完全没有、但可以用旧方块贴图代替的
#   （对应需求「新增的树种、树叶都复用原本的贴图」）
# ---------------------------------------------------------------------------
LAST_RESORT = {
    # ---- 木材：0.14 官方表只有 wood / acacia_wood，Java 的 log/wood 都映射到 wood ----
    "oak_log": ("wood", 0), "oak_wood": ("wood", 0),
    "spruce_log": ("wood", 1), "spruce_wood": ("wood", 1),
    "birch_log": ("wood", 2), "birch_wood": ("wood", 2),
    "jungle_log": ("wood", 3), "jungle_wood": ("wood", 3),
    "acacia_log": ("acacia_wood", 0), "acacia_wood": ("acacia_wood", 0),
    "dark_oak_log": ("acacia_wood", 1), "dark_oak_wood": ("acacia_wood", 1),
    "acacia_leaves": ("acacia_leaves", 0), "dark_oak_leaves": ("acacia_leaves", 1),
    "stripped_oak_log": ("wood", 0), "stripped_oak_wood": ("wood", 0),
    "stripped_spruce_log": ("wood", 1), "stripped_spruce_wood": ("wood", 1),
    "stripped_birch_log": ("wood", 2), "stripped_birch_wood": ("wood", 2),
    "stripped_jungle_log": ("wood", 3), "stripped_jungle_wood": ("wood", 3),
    "stripped_acacia_log": ("acacia_wood", 0), "stripped_acacia_wood": ("acacia_wood", 0),
    "stripped_dark_oak_log": ("acacia_wood", 1), "stripped_dark_oak_wood": ("acacia_wood", 1),

    # ---- 紫颂（1.14 新增）：复用旧石头/石英贴图 ----
    "purpur_block": ("block_of_quartz", 0),
    "purpur_pillar": ("block_of_quartz", 2),
    "chorus_flower": ("block_of_quartz", 0),
    "chorus_plant": ("block_of_quartz", 0),

    # ---- 骨头块：复用石英贴图 ----
    "bone_block": ("block_of_quartz", 0),

    # ---- 海晶/暗海晶：复用青金石块 ----
    "prismarine": ("lapis_lazuli_block", 0),
    "prismarine_bricks": ("lapis_lazuli_block", 0),
    "dark_prismarine": ("lapis_lazuli_block", 0),

    # ---- 灯笼/海晶灯：复用萤石 ----
    "sea_lantern": ("glowstone", 0),
    "beacon": ("block_of_gold", 0),
    "conduit": ("block_of_gold", 0),

    # ---- 苔藓块 / 史莱姆块 ----
    "slime_block": ("wool", 0),
    "magma_block": ("netherrack", 0),

    # ---- 甘蔗 / 海带 ----
    "sugar_cane": ("sugar_cane", None),
    "kelp": ("vines", None),
    "kelp_plant": ("vines", None),
    "lily_pad": ("lily_pad", None),

    # ---- 瓜 / 南瓜 ----
    "melon": ("melon", None),
    "carved_pumpkin": ("pumpkin", None),

    # ---- 音符盒 ----
    "note_block": ("note_block", None),

    # ---- 活塞 / 观察者 / 掉落器 / 漏斗 / 命令方块：0.14 无 → 复用工作台等 ----
    "piston": ("update_game_block", None),
    "sticky_piston": ("update_game_block", None),
    "moving_piston": ("update_game_block", None),
    "piston_head": ("update_game_block", None),
    "observer": ("update_game_block", None),
    "dropper": ("dispenser", None),
    "hopper": ("chest", None),
    "command_block": ("update_game_block", None),
    "chain_command_block": ("update_game_block", None),
    "repeating_command_block": ("update_game_block", None),
    "structure_block": ("update_game_block", None),
    "structure_void": ("update_game_block", None),

    # ---- 末地传送门 / 末地烛 / 末影箱 ----
    "end_portal": ("end_portal_frame", None),
    "end_gateway": ("end_portal_frame", None),
    "end_rod": ("end_portal_frame", None),
    "ender_chest": ("chest", None),

    # ---- 红石中继器 / 比较器 / 压力板 ----
    "repeater": ("redstone_repeater", None),
    "comparator": ("redstone_repeater", None),
    "light_weighted_pressure_plate": ("weighted_pressure_plate", None),

    # ---- 草方块 / 甜菜根 ----
    "grass_block": ("grass_block", None),
    "beetroots": ("beetroot", None),

    # ---- 蘑菇柄 ----
    "mushroom_stem": ("brown_mushroom", None),

    # ---- 下界传送门 ----
    "nether_portal": ("portal", None),
}

# ---------------------------------------------------------------------------
# Java 1.13/1.14 名 → Bedrock 0.14 官方名 的别名表
#   （Bedrock 0.14 官方表用的是旧命名体系：wood/log、note_block、block_of_gold…）
# ---------------------------------------------------------------------------
BEDROCK_ALIAS = {
    "oak_log": "wood", "spruce_log": "wood", "birch_log": "wood", "jungle_log": "wood",
    "oak_wood": "wood", "spruce_wood": "wood", "birch_wood": "wood", "jungle_wood": "wood",
    "stripped_oak_log": "wood", "stripped_spruce_log": "wood", "stripped_birch_log": "wood",
    "stripped_jungle_log": "wood",
    "stripped_oak_wood": "wood", "stripped_spruce_wood": "wood", "stripped_birch_wood": "wood",
    "stripped_jungle_wood": "wood",
    "acacia_log": "acacia_wood", "dark_oak_log": "dark_oak_wood",
    "stripped_acacia_log": "acacia_wood", "stripped_dark_oak_log": "dark_oak_wood",
    "stripped_acacia_wood": "acacia_wood", "stripped_dark_oak_wood": "dark_oak_wood",
    "oak_leaves": "leaves", "spruce_leaves": "leaves", "birch_leaves": "leaves",
    "jungle_leaves": "leaves", "acacia_leaves": "acacia_leaves", "dark_oak_leaves": "acacia_leaves",
    "note_block": "note_block",
    "gold_block": "block_of_gold", "iron_block": "block_of_iron",
    "diamond_block": "block_of_diamond", "emerald_block": "block_of_emerald",
    "coal_block": "block_of_coal", "redstone_block": "block_of_redstone",
    "lapis_block": "lapis_lazuli_block", "lapis_ore": "lapis_lazuli_ore",
    "jack_o_lantern": "jack_o'lantern",
    "melon": "melon", "carved_pumpkin": "pumpkin",
    "redstone_lamp": "redstone_lamp",
    "unpowered_repeater": "redstone_repeater",
    "unpowered_comparator": "redstone_repeater",
    "daylight_detector": "daylight_sensor",
    "inverted_daylight_detector": "inverted_daylight_sensor",
    "powered_rail": "powered_rail",
    "repeater": "redstone_repeater",
    "comparator": "redstone_repeater",
    "hopper_block": "hopper_block",
    "hopper": "hopper_block",
    "observer": "update_game_block",
    "command_block": "update_game_block",
    "chain_command_block": "update_game_block",
    "repeating_command_block": "update_game_block",
    "structure_block": "update_game_block",
    "structure_void": "update_game_block",
    "grass_block": "grass_block",
    "sugar_cane": "sugar_cane",
    "beetroots": "beetroot",
    "carrots": "carrots",
    "potatoes": "potato",
    "wheat": "crops",
    "vine": "vines",
    "lily_pad": "lily_pad",
    "kelp": "vines", "kelp_plant": "vines",
    "nether_portal": "portal",
    "end_portal": "end_portal_frame",
    "end_gateway": "end_portal_frame",
    "end_rod": "end_portal_frame",
    "mob_spawner": "monster_spawner",
    "spawner": "monster_spawner",
    "infested_stone": "monster_egg",
    "infested_cobblestone": "monster_egg",
    "infested_stone_bricks": "monster_egg",
    "infested_mossy_stone_bricks": "monster_egg",
    "infested_cracked_stone_bricks": "monster_egg",
    "infested_chiseled_stone_bricks": "monster_egg",
    "wall_sign": "sign", "oak_sign": "sign", "oak_wall_sign": "sign",
    "standing_sign": "sign",
    "skeleton_skull": "mob_head", "wither_skeleton_skull": "mob_head",
    "zombie_head": "mob_head", "player_head": "mob_head", "creeper_head": "mob_head",
    "dragon_head": "mob_head",
    "creeper_wall_head": "mob_head", "dragon_wall_head": "mob_head",
    "skeleton_wall_skull": "mob_head", "wither_skeleton_wall_skull": "mob_head",
    "zombie_wall_head": "mob_head", "player_wall_head": "mob_head",
    "wall_torch": "torch", "redstone_wall_torch": "redstone_torch",
    "wall_banner": "sign", "white_banner": "sign",
    "red_bed": "bed", "white_bed": "bed", "blue_bed": "bed", "yellow_bed": "bed",
    "lime_bed": "bed", "pink_bed": "bed", "gray_bed": "bed", "light_gray_bed": "bed",
    "cyan_bed": "bed", "purple_bed": "bed", "brown_bed": "bed", "green_bed": "bed",
    "black_bed": "bed", "orange_bed": "bed", "magenta_bed": "bed",
    "light_blue_bed": "bed",
    "snow_block": "snow", "snow": "snow",
    "ice": "ice", "packed_ice": "packed_ice", "blue_ice": "packed_ice",
    "frosted_ice": "packed_ice",
    "slime_block": "slime",
    "magma_block": "magma", "magma": "magma",
    "sea_lantern": "glowstone",
    "prismarine": "lapis_lazuli_block",
    "prismarine_bricks": "lapis_lazuli_block",
    "dark_prismarine": "lapis_lazuli_block",
    "sea_pickle": "tall_grass",
    "brown_mushroom": "brown_mushroom", "red_mushroom": "red_mushroom",
    "brown_mushroom_block": "brown_mushroom", "red_mushroom_block": "red_mushroom",
    "mushroom_stem": "brown_mushroom",
    "crimson_fungus": "red_mushroom", "crimson_stem": "red_mushroom",
    "warped_fungus": "brown_mushroom", "warped_stem": "brown_mushroom",
    "nether_wart": "nether_wart", "nether_sprouts": "nether_wart",
    "dried_kelp_block": "hay_bale",
    "potted_oak_sapling": "flower_pot", "potted_spruce_sapling": "flower_pot",
    "potted_birch_sapling": "flower_pot", "potted_jungle_sapling": "flower_pot",
    "potted_acacia_sapling": "flower_pot", "potted_dark_oak_sapling": "flower_pot",
    "potted_poppy": "flower_pot", "potted_dandelion": "flower_pot",
    "potted_blue_orchid": "flower_pot", "potted_allium": "flower_pot",
    "potted_azure_bluet": "flower_pot", "potted_red_tulip": "flower_pot",
    "potted_orange_tulip": "flower_pot", "potted_white_tulip": "flower_pot",
    "potted_pink_tulip": "flower_pot", "potted_oxeye_daisy": "flower_pot",
    "potted_red_mushroom": "flower_pot", "potted_brown_mushroom": "flower_pot",
    "potted_dead_bush": "flower_pot", "potted_cactus": "flower_pot",
    "potted_fern": "flower_pot",
    "sunflower": "sunflower", "lilac": "sunflower", "rose_bush": "sunflower",
    "large_fern": "tall_grass", "peony": "sunflower",
    "chorus_flower": "purpur_block", "chorus_plant": "purpur_block",
    "purpur_block": "purpur_block", "purpur_pillar": "purpur_block",
    "purpur_stairs": "purpur_block", "purpur_slab": "purpur_block",
    "end_stone_bricks": "end_stone",
    "dragon_egg": "end_stone",
    "beacon": "gold_block", "conduit": "gold_block",
    "jukebox": "note_block",
    "dropper": "dispenser",
    "piston": "update_game_block", "sticky_piston": "update_game_block",
    "piston_head": "update_game_block", "moving_piston": "update_game_block",
    "bone_block": "bone_block",
    "coral": "wool", "coral_block": "wool", "coral_fan": "wool",
    "brain_coral": "wool", "bubble_coral": "wool", "fire_coral": "wool",
    "horn_coral": "wool", "tube_coral": "wool",
    "brain_coral_block": "wool", "bubble_coral_block": "wool",
    "fire_coral_block": "wool", "horn_coral_block": "wool", "tube_coral_block": "wool",
    "brain_coral_fan": "wool", "bubble_coral_fan": "wool", "fire_coral_fan": "wool",
    "horn_coral_fan": "wool", "tube_coral_fan": "wool",
    "brain_coral_wall_fan": "wool", "bubble_coral_wall_fan": "wool",
    "fire_coral_wall_fan": "wool", "horn_coral_wall_fan": "wool",
    "tube_coral_wall_fan": "wool",
    "dead_brain_coral_block": "wool", "dead_bubble_coral_block": "wool",
    "dead_fire_coral_block": "wool", "dead_horn_coral_block": "wool",
    "dead_tube_coral_block": "wool",
    "dead_brain_coral_fan": "wool", "dead_bubble_coral_fan": "wool",
    "dead_fire_coral_fan": "wool", "dead_horn_coral_fan": "wool",
    "dead_tube_coral_fan": "wool",
    "dead_brain_coral_wall_fan": "wool", "dead_bubble_coral_wall_fan": "wool",
    "dead_fire_coral_wall_fan": "wool", "dead_horn_coral_wall_fan": "wool",
    "dead_tube_coral_wall_fan": "wool",
    "sugar_cane": "sugar_cane",
    "nether_quartz_ore": "nether_quartz_ore",
    "cobblestone_stairs": "cobblestone_stairs",
    "mossy_cobblestone_wall": "cobblestone_wall",
    "sandstone_slab": "stone_slab", "red_sandstone_slab": "stone_slab",
    "sandstone_stairs": "sandstone_stairs",
    "red_sandstone_stairs": "sandstone_stairs",
    "prismarine_slab": "stone_slab", "prismarine_stairs": "brick_stairs",
    "prismarine_brick_slab": "stone_slab", "prismarine_brick_stairs": "brick_stairs",
    "dark_prismarine_slab": "stone_slab", "dark_prismarine_stairs": "brick_stairs",
    "white_wool": "wool", "orange_wool": "wool", "magenta_wool": "wool",
    "light_blue_wool": "wool", "yellow_wool": "wool", "lime_wool": "wool",
    "pink_wool": "wool", "gray_wool": "wool", "light_gray_wool": "wool",
    "cyan_wool": "wool", "purple_wool": "wool", "blue_wool": "wool",
    "brown_wool": "wool", "green_wool": "wool", "red_wool": "wool", "black_wool": "wool",
    "white_stained_glass": "glass", "orange_stained_glass": "glass",
    "magenta_stained_glass": "glass", "light_blue_stained_glass": "glass",
    "yellow_stained_glass": "glass", "lime_stained_glass": "glass",
    "pink_stained_glass": "glass", "gray_stained_glass": "glass",
    "light_gray_stained_glass": "glass", "cyan_stained_glass": "glass",
    "purple_stained_glass": "glass", "blue_stained_glass": "glass",
    "brown_stained_glass": "glass", "green_stained_glass": "glass",
    "red_stained_glass": "glass", "black_stained_glass": "glass",
}

# 收尾：最后一批物品替代
ITEM_FINAL = {
    "charcoal": ("coal", None),
    "cocoa_beans": ("cocoa", None),
    "dried_kelp": ("sugar_cane", None),
    "elytra": ("leather_chestplate", None),
    "ender_eye": ("glass_bottle", None),
    "ender_pearl": ("glass_bottle", None),
    "fire_charge": ("fire", None),
    "ink_sac": ("lapis_lazuli_block", None),
    "lapis_lazuli": ("lapis_lazuli_block", None),
    "leather_horse_armor": ("leather_chestplate", None),
    "lingering_potion": ("potion", None),
    "shulker_box": ("hardened_clay", None),
    "terracotta": ("hardened_clay", None),
    "red_nether_brick_wall": ("nether_brick_fence", None),
    "music_disc_11": ("bow", None),
    "music_disc_13": ("bow", None),
    "music_disc_blocks": ("bow", None),
    "music_disc_cat": ("bow", None),
    "music_disc_chirp": ("bow", None),
    "music_disc_far": ("bow", None),
    "music_disc_mall": ("bow", None),
    "music_disc_mellohi": ("bow", None),
    "music_disc_stal": ("bow", None),
    "music_disc_strad": ("bow", None),
    "music_disc_wait": ("bow", None),
    "music_disc_ward": ("bow", None),
    "elytra": ("leather_tunic", None),
    "ender_eye": ("glass_bottle", None),
    "leather_horse_armor": ("leather_tunic", None),
}

# ---------------------------------------------------------------------------
# 物品侧的方块形态 / 通用兜底
#   Bedrock 里「混凝土/陶瓦/地毯/潜影盒」这些是物品形态，
#   Bedrock 0.14 物品表里只有 wool / stained_clay / carpet 等家族名，
#   具体颜色靠 meta 区分（0.14 物品表的 dye 就是 16 色）。
# ---------------------------------------------------------------------------
ITEM_FAMILY_META = {
    # (bedrock 物品名, 颜色 meta)
    "concrete": ("stained_clay", 0),
    "concrete_powder": ("stained_clay", 0),
    "terracotta": ("hardened_clay", 0),
    "glazed_terracotta": ("stained_clay", 0),
    "shulker_box": ("hardened_clay", 8),
    "carpet": ("carpet", 0),
    "stained_glass_pane": ("glass_pane", 0),
    "banner": ("sign", 0),
    "wall_banner": ("sign", 0),
    "spawn_egg": ("spawn_egg", 0),
}

# 刷怪蛋统一 → Bedrock spawn_egg
SPAWN_EGG_SUFFIX = "_spawn_egg"

# 通用单件替代（物品层面）
ITEM_GENERIC = {
    "armor_stand": "bookshelf",
    "barrier": "obsidian",
    "bone_meal": "bone",
    "carrot_on_a_stick": "fishing_rod",
    "chorus_fruit": "apple",
    "popped_chorus_fruit": "baked_potato",
    "clay_ball": "clay",
    "cocoa_beans": "wheat_seeds",
    "debug_stick": "stick",
    "enchanting_table": "enchantment_table",
    "elytra": "leather_chestplate",
    "enchanted_golden_apple": "golden_apple",
    "end_crystal": "glass",
    "ender_eye": "ender_pearl",
    "experience_bottle": "bottle_o'_enchanting",
    "fire_charge": "fire_charge",
    "glistering_melon_slice": "melon",
    "ink_sac": "lapis_lazuli",
    "iron_nugget": "iron_ingot",
    "lava_bucket": "lava",
    "milk_bucket": "bucket",
    "water_bucket": "water",
    "cod_bucket": "raw_fish",
    "salmon_bucket": "raw_fish",
    "tropical_fish_bucket": "raw_fish",
    "pufferfish_bucket": "raw_fish",
    "nether_star": "golden_apple",
    "quartz": "nether_quartz",
    "rabbit_foot": "rabbit_hide",
    "rabbit_hide": "leather",
    "shield": "iron_chestplate",
    "slime_ball": "slimeball",
    "wheat_seeds": "seeds",
    "sweet_berries": "apple",
    "grass": "seeds",
    "mossy_cobblestone": "cobblestone",
    "red_nether_bricks": "nether_brick",
    "chainmail_boots": "iron_boots",
    "chainmail_chestplate": "iron_chestplate",
    "chainmail_helmet": "iron_helmet",
    "chainmail_leggings": "iron_leggings",
    "diamond_horse_armor": "iron_chestplate",
    "golden_horse_armor": "iron_chestplate",
    "iron_horse_armor": "iron_chestplate",
    "leather_horse_armor": "leather_chestplate",
    "leather_chestplate": "leather_tunic",
    "leather_helmet": "leather_cap",
    "leather_leggings": "leather_pants",
    "iron_nugget": "iron_ingot",
    "acacia_stairs": "oak_wood_stairs",
    "birch_stairs": "birch_wood_stairs",
    "dark_oak_stairs": "dark_oak_wood_stairs",
    "jungle_stairs": "jungle_wood_stairs",
    "oak_stairs": "oak_wood_stairs",
    "spruce_stairs": "spruce_wood_stairs",
    "purpur_stairs": "quartz_stairs",
    "heavy_weighted_pressure_plate": "weighted_pressure_plate",
    "music_disc_11": "record",
    "music_disc_13": "record",
    "music_disc_blocks": "record",
    "music_disc_cat": "record",
    "music_disc_chirp": "record",
    "music_disc_far": "record",
    "music_disc_mall": "record",
    "music_disc_mellohi": "record",
    "music_disc_stal": "record",
    "music_disc_strad": "record",
    "music_disc_wait": "record",
    "music_disc_ward": "record",
    "chest_minecart": "minecart",
    "command_block_minecart": "minecart",
    "furnace_minecart": "minecart",
    "hopper_minecart": "minecart",
    "tnt_minecart": "minecart",
}

# ---------------------------------------------------------------------------
# Java 1.14 新增物品的降级替代（0.14.3 无 → 复用旧物品贴图）
# ---------------------------------------------------------------------------
ITEM_114_RULES = {
    # 染料：0.14.3 只有通用 dye → 复用 dye
    "white_dye": ("dye", 0), "orange_dye": ("dye", 1), "magenta_dye": ("dye", 2),
    "light_blue_dye": ("dye", 3), "yellow_dye": ("dye", 4), "lime_dye": ("dye", 5),
    "pink_dye": ("dye", 6), "gray_dye": ("dye", 7), "light_gray_dye": ("dye", 8),
    "cyan_dye": ("dye", 9), "purple_dye": ("dye", 10), "blue_dye": ("dye", 11),
    "brown_dye": ("dye", 12), "green_dye": ("dye", 13), "red_dye": ("dye", 14),
    "black_dye": ("dye", 15),

    # 旗帜图案：复用书
    "creeper_banner_pattern": ("book", None),
    "flower_banner_pattern": ("book", None),
    "globe_banner_pattern": ("book", None),
    "mojang_banner_pattern": ("book", None),
    "skull_banner_pattern": ("book", None),

    # 刷怪蛋：0.14.3 有 spawn_egg → 复用
    "cat_spawn_egg": ("spawn_egg", None),
    "fox_spawn_egg": ("spawn_egg", None),
    "panda_spawn_egg": ("spawn_egg", None),
    "pillager_spawn_egg": ("spawn_egg", None),
    "ravager_spawn_egg": ("spawn_egg", None),
    "trader_llama_spawn_egg": ("spawn_egg", None),
    "wandering_trader_spawn_egg": ("spawn_egg", None),

    # 1.14 新增工具方块 / 功能方块 → 复用旧方块物品
    "bamboo": ("sugar_cane", None),
    "barrel": ("chest", None),
    "bell": ("iron_ingot", None),
    "blast_furnace": ("furnace", None),
    "smoker": ("furnace", None),
    "cartography_table": ("crafting_table", None),
    "composter": ("crafting_table", None),
    "fletching_table": ("crafting_table", None),
    "grindstone": ("stonecutter", None),
    "lectern": ("bookshelf", None),
    "loom": ("crafting_table", None),
    "smithing_table": ("crafting_table", None),
    "stonecutter": ("stonecutter", None),
    "jigsaw": ("crafting_table", None),
    "campfire": ("torch", None),
    "lantern": ("torch", None),
    "scaffolding": ("fence", None),
    "crossbow": ("bow", None),
    "sweet_berries": ("apple", None),
    "suspicious_stew": ("mushroom_stew", None),
    "cornflower": ("dandelion", None),
    "lily_of_the_valley": ("dandelion", None),
    "wither_rose": ("dandelion", None),

    # 墙 / 台阶 / 楼梯：复用旧家族
    "andesite_wall": ("cobblestone_wall", None),
    "diorite_wall": ("cobblestone_wall", None),
    "granite_wall": ("cobblestone_wall", None),
    "brick_wall": ("cobblestone_wall", None),
    "prismarine_wall": ("cobblestone_wall", None),
    "sandstone_wall": ("cobblestone_wall", None),
    "red_sandstone_wall": ("cobblestone_wall", None),
    "nether_brick_wall": ("nether_brick_fence", None),
    "stone_brick_wall": ("cobblestone_wall", None),
    "end_stone_brick_wall": ("cobblestone_wall", None),
    "mossy_cobblestone_wall": ("cobblestone_wall", None),
    "mossy_stone_brick_wall": ("cobblestone_wall", None),

    "andesite_slab": ("stone_slab", 0),
    "andesite_stairs": ("stone_brick_stairs", None),
    "diorite_slab": ("stone_slab", 0),
    "diorite_stairs": ("stone_brick_stairs", None),
    "granite_slab": ("stone_slab", 0),
    "granite_stairs": ("stone_brick_stairs", None),
    "polished_andesite_slab": ("stone_slab", 0),
    "polished_andesite_stairs": ("stone_brick_stairs", None),
    "polished_diorite_slab": ("stone_slab", 0),
    "polished_diorite_stairs": ("stone_brick_stairs", None),
    "polished_granite_slab": ("stone_slab", 0),
    "polished_granite_stairs": ("stone_brick_stairs", None),
    "brick_slab": ("stone_slab", 4),
    "brick_stairs": ("brick_stairs", None),
    "smooth_sandstone_slab": ("stone_slab", 1),
    "smooth_sandstone_stairs": ("sandstone_stairs", None),
    "cut_sandstone_slab": ("stone_slab", 1),
    "smooth_red_sandstone_slab": ("stone_slab", 1),
    "smooth_red_sandstone_stairs": ("sandstone_stairs", None),
    "cut_red_sandstone_slab": ("stone_slab", 1),
    "smooth_stone_slab": ("stone_slab", 0),
    "smooth_stone_stairs": ("stone_brick_stairs", None),
    "smooth_quartz_slab": ("stone_slab", 7),
    "smooth_quartz_stairs": ("quartz_stairs", None),
    "mossy_cobblestone_slab": ("stone_slab", 3),
    "mossy_cobblestone_stairs": ("cobblestone_stairs", None),
    "mossy_stone_brick_slab": ("stone_slab", 5),
    "mossy_stone_brick_stairs": ("stone_brick_stairs", None),
    "red_nether_brick_slab": ("stone_slab", 6),
    "red_nether_brick_stairs": ("nether_brick_stairs", None),
    "end_stone_brick_slab": ("stone_slab", 0),
    "end_stone_brick_stairs": ("stone_brick_stairs", None),
    "stone_stairs": ("stone_brick_stairs", None),
    "prismarine_slab": ("stone_slab", 0),
    "prismarine_stairs": ("brick_stairs", None),

    # 告示牌
    "oak_sign": ("sign", None), "spruce_sign": ("sign", None),
    "birch_sign": ("sign", None), "jungle_sign": ("sign", None),
    "acacia_sign": ("sign", None), "dark_oak_sign": ("sign", None),

    # 珊瑚
    "dead_brain_coral": ("brown_mushroom", None),
    "dead_bubble_coral": ("brown_mushroom", None),
    "dead_fire_coral": ("brown_mushroom", None),
    "dead_horn_coral": ("brown_mushroom", None),
    "dead_tube_coral": ("brown_mushroom", None),

    "leather_horse_armor": ("leather_chestplate", None),
}

# ---------------------------------------------------------------------------
# Java 1.12 旧名 → 1.13/1.14 新名 的完整对照
#   键 = 1.13/1.14 新名，值 = (Bedrock 0.14 方块名, meta)
#   meta=None 表示该方块在 Bedrock 0.14 里没有 meta 变体
# ---------------------------------------------------------------------------
def _build_rename_table():
    t = {}

    # ---- 木材家族：Bedrock 0.14 的 meta 顺序 = oak,spruce,birch,jungle,acacia,dark_oak ----
    wood_meta = {"oak": 0, "spruce": 1, "birch": 2, "jungle": 3, "acacia": 4, "dark_oak": 5}
    for w, m in wood_meta.items():
        t["%s_planks" % w] = ("wood_planks", m)
        t["%s_log" % w] = ("log", m)
        t["%s_wood" % w] = ("log", m)
        t["stripped_%s_log" % w] = ("log", m)
        t["stripped_%s_wood" % w] = ("log", m)
        t["%s_leaves" % w] = ("leaves", m)
        t["%s_sapling" % w] = ("sapling", m)
        t["%s_wooden_stairs" % w] = ("wooden_stairs", m)
        t["%s_slab" % w] = ("stone_slab", 2)
        t["%s_wooden_slab" % w] = ("stone_slab", 2)
        t["%s_stairs" % w] = ("wooden_stairs", m)
        t["%s_door" % w] = ("wooden_door", m)
        t["%s_trapdoor" % w] = ("trapdoor", m)
        t["%s_pressure_plate" % w] = ("wooden_pressure_plate", m)
        t["%s_button" % w] = ("wooden_button", m)
        t["%s_fence_gate" % w] = ("fence_gate", m)
        t["%s_fence" % w] = ("fence", m)
        t["%s_standing_sign" % w] = ("standing_sign", m)
        t["%s_wall_sign" % w] = ("wall_sign", m)
        t["%s_boat" % w] = ("boat", m)

    # ---- 1.13 石头变体：Bedrock 0.14 的 stone id=1 有 7 个 meta ----
    t["granite"] = ("stone", 1)
    t["polished_granite"] = ("stone", 2)
    t["diorite"] = ("stone", 3)
    t["polished_diorite"] = ("stone", 4)
    t["andesite"] = ("stone", 5)
    t["polished_andesite"] = ("stone", 6)

    # ---- 基础改名 ----
    simple = {
        "grass_block": ("grass", None),
        "coarse_dirt": ("dirt", 1),
        "podzol": ("podzol", 0),
        "oak_slab": ("stone_slab", 2),
        "spruce_slab": ("stone_slab", 2),
        "birch_slab": ("stone_slab", 2),
        "jungle_slab": ("stone_slab", 2),
        "acacia_slab": ("stone_slab", 2),
        "dark_oak_slab": ("stone_slab", 2),
        "petrified_oak_slab": ("stone_slab", 2),
        "cobblestone_slab": ("stone_slab", 3),
        "brick_slab": ("stone_slab", 4),
        "stone_brick_slab": ("stone_slab", 5),
        "nether_brick_slab": ("stone_slab", 6),
        "quartz_slab": ("stone_slab", 7),
        "stone_slab": ("stone_slab", 0),
        "smooth_stone": ("stone", 0),
        "smooth_sandstone": ("sandstone", 2),
        "chiseled_sandstone": ("sandstone", 1),
        "cut_sandstone": ("sandstone", 0),
        "red_sand": ("sand", 1),
        "wet_sponge": ("sponge", 1),
        "note_block": ("noteblock", None),
        "powered_rail": ("powered_rail", None),
        "detector_rail": ("detector_rail", None),
        "cobweb": ("cobweb", None),
        "fern": ("tall_grass", 2),
        "short_grass": ("tall_grass", 1),
        "tall_grass": ("tall_grass", 1),
        "dead_bush": ("dead_bush", None),
        "dandelion": ("flower", 0),
        "poppy": ("flower", 0),
        "blue_orchid": ("flower", 1),
        "allium": ("flower", 2),
        "azure_bluet": ("flower", 3),
        "red_tulip": ("flower", 4),
        "orange_tulip": ("flower", 5),
        "white_tulip": ("flower", 6),
        "pink_tulip": ("flower", 7),
        "oxeye_daisy": ("flower", 8),
        "cornflower": ("flower", 8),
        "lily_of_the_valley": ("flower", 8),
        "wither_rose": ("flower", 8),
        "brown_mushroom": ("brown_mushroom", 0),
        "red_mushroom": ("red_mushroom", 0),
        "brown_mushroom_block": ("brown_mushroom_block", None),
        "red_mushroom_block": ("red_mushroom_block", None),
        "mushroom_stem": ("brown_mushroom_block", None),
        "crimson_fungus": ("red_mushroom_block", None),
        "crimson_stem": ("red_mushroom_block", None),
        "warped_fungus": ("brown_mushroom_block", None),
        "warped_stem": ("brown_mushroom_block", None),
        "nether_sprouts": ("nether_wart", 0),
        "sugar_cane": ("reeds", None),
        "bamboo": ("bamboo", None),
        "cactus": ("cactus", None),
        "vine": ("vine", None),
        "lily_pad": ("water_lily", None),
        "carved_pumpkin": ("carved_pumpkin", None),
        "pumpkin": ("pumpkin", None),
        "melon": ("melon_block", None),
        "attached_pumpkin_stem": ("pumpkin_stem", 0),
        "attached_melon_stem": ("melon_stem", 0),
        "hay_block": ("hay_bale", None),
        "beetroots": ("beetroot_block", None),
        "carrots": ("carrot_block", None),
        "potatoes": ("potato_block", None),
        "wheat": ("wheat_block", None),
        "farmland": ("farmland", None),
        "water": ("water", None),
        "lava": ("lava", None),
        "bubble_column": ("water", None),
        "cave_air": ("air", None),
        "void_air": ("air", None),
        "moving_piston": ("piston", None),
        "piston": ("piston", None),
        "sticky_piston": ("sticky_piston", None),
        "observer": ("observer", None),
        "hopper": ("hopper_block", None),
        "dropper": ("dropper", None),
        "dispenser": ("dispenser", None),
        "furnace": ("furnace", None),
        "lit_furnace": ("furnace", None),
        "blast_furnace": ("furnace", None),
        "smoker": ("furnace", None),
        "chest": ("chest", None),
        "trapped_chest": ("trapped_chest", None),
        "ender_chest": ("ender_chest", None),
        "crafting_table": ("crafting_table", None),
        "anvil": ("anvil", 0),
        "chipped_anvil": ("anvil", 1),
        "damaged_anvil": ("anvil", 2),
        "beacon": ("beacon", None),
        "conduit": ("beacon", None),
        "enchanting_table": ("enchanting_table", None),
        "brewing_stand": ("brewing_stand", None),
        "cauldron": ("cauldron", None),
        "end_portal": ("end_portal", None),
        "end_portal_frame": ("end_portal_frame", None),
        "end_stone": ("end_stone", None),
        "nether_portal": ("nether_portal", None),
        "spawner": ("monster_spawner", None),
        "infested_stone": ("monster_egg", 0),
        "infested_cobblestone": ("monster_egg", 1),
        "infested_stone_bricks": ("monster_egg", 2),
        "infested_mossy_stone_bricks": ("monster_egg", 3),
        "infested_cracked_stone_bricks": ("monster_egg", 4),
        "infested_chiseled_stone_bricks": ("monster_egg", 5),
        "cocoa": ("cocoa", None),
        "tripwire": ("tripwire", None),
        "tripwire_hook": ("tripwire_hook", None),
        "iron_bars": ("iron_bars", None),
        "chain": ("iron_bars", None),
        "ladder": ("ladder", None),
        "lever": ("lever", None),
        "stone_pressure_plate": ("stone_pressure_plate", None),
        "light_weighted_pressure_plate": ("light_weighted_pressure_plate", None),
        "heavy_weighted_pressure_plate": ("heavy_weighted_pressure_plate", None),
        "stone_button": ("stone_button", None),
        "polished_blackstone_button": ("stone_button", None),
        "oak_button": ("wooden_button", 0),
        "spruce_button": ("wooden_button", 1),
        "birch_button": ("wooden_button", 2),
        "jungle_button": ("wooden_button", 3),
        "acacia_button": ("wooden_button", 4),
        "dark_oak_button": ("wooden_button", 5),
        "oak_pressure_plate": ("wooden_pressure_plate", 0),
        "spruce_pressure_plate": ("wooden_pressure_plate", 1),
        "birch_pressure_plate": ("wooden_pressure_plate", 2),
        "jungle_pressure_plate": ("wooden_pressure_plate", 3),
        "acacia_pressure_plate": ("wooden_pressure_plate", 4),
        "dark_oak_pressure_plate": ("wooden_pressure_plate", 5),
        "oak_trapdoor": ("trapdoor", 0),
        "spruce_trapdoor": ("trapdoor", 1),
        "birch_trapdoor": ("trapdoor", 2),
        "jungle_trapdoor": ("trapdoor", 3),
        "acacia_trapdoor": ("trapdoor", 4),
        "dark_oak_trapdoor": ("trapdoor", 5),
        "oak_door": ("wooden_door", 0),
        "spruce_door": ("wooden_door", 1),
        "birch_door": ("wooden_door", 2),
        "jungle_door": ("wooden_door", 3),
        "acacia_door": ("wooden_door", 4),
        "dark_oak_door": ("wooden_door", 5),
        "oak_fence": ("fence", 0),
        "spruce_fence": ("fence", 0),
        "birch_fence": ("fence", 0),
        "jungle_fence": ("fence", 0),
        "acacia_fence": ("fence", 0),
        "dark_oak_fence": ("fence", 0),
        "oak_fence_gate": ("fence_gate", 0),
        "spruce_fence_gate": ("fence_gate", 1),
        "birch_fence_gate": ("fence_gate", 2),
        "jungle_fence_gate": ("fence_gate", 3),
        "acacia_fence_gate": ("fence_gate", 4),
        "dark_oak_fence_gate": ("fence_gate", 5),
        "oak_sign": ("standing_sign", 0),
        "spruce_sign": ("standing_sign", 1),
        "birch_sign": ("standing_sign", 2),
        "jungle_sign": ("standing_sign", 3),
        "acacia_sign": ("standing_sign", 4),
        "dark_oak_sign": ("standing_sign", 5),
        "oak_wall_sign": ("wall_sign", 0),
        "spruce_wall_sign": ("wall_sign", 1),
        "birch_wall_sign": ("wall_sign", 2),
        "jungle_wall_sign": ("wall_sign", 3),
        "acacia_wall_sign": ("wall_sign", 4),
        "dark_oak_wall_sign": ("wall_sign", 5),
        "oak_stairs": ("wooden_stairs", 0),
        "spruce_stairs": ("wooden_stairs", 1),
        "birch_stairs": ("wooden_stairs", 2),
        "jungle_stairs": ("wooden_stairs", 3),
        "acacia_stairs": ("wooden_stairs", 4),
        "dark_oak_stairs": ("wooden_stairs", 5),
        "bricks": ("bricks", None),
        "brick_block": ("bricks", None),
        "brick_stairs": ("brick_stairs", None),
        "stone_bricks": ("stone_brick", 0),
        "mossy_stone_bricks": ("stone_brick", 1),
        "cracked_stone_bricks": ("stone_brick", 2),
        "chiseled_stone_bricks": ("stone_brick", 3),
        "stone_brick_stairs": ("stone_brick_stairs", None),
        "mossy_stone_brick_stairs": ("stone_brick_stairs", None),
        "nether_bricks": ("nether_brick", None),
        "nether_brick_fence": ("nether_brick_fence", None),
        "nether_brick_stairs": ("nether_brick_stairs", None),
        "chiseled_nether_bricks": ("nether_brick", None),
        "cracked_nether_bricks": ("nether_brick", None),
        "quartz_block": ("block_of_quartz", 0),
        "chiseled_quartz_block": ("block_of_quartz", 1),
        "quartz_pillar": ("block_of_quartz", 2),
        "smooth_quartz": ("block_of_quartz", 0),
        "quartz_bricks": ("block_of_quartz", 0),
        "quartz_stairs": ("quartz_stairs", None),
        "prismarine": ("prismarine", None),
        "prismarine_bricks": ("prismarine", None),
        "dark_prismarine": ("prismarine", None),
        "sea_lantern": ("sea_lantern", None),
        "sea_pickle": ("tall_grass", 1),
        "kelp": ("vine", None),
        "kelp_plant": ("vine", None),
        "dried_kelp_block": ("hay_bale", None),
        "sea_grass": ("tall_grass", 1),
        "tall_seagrass": ("tall_grass", 1),
        "seagrass": ("tall_grass", 1),
        "redstone_wire": ("redstone_wire", None),
        "redstone_torch": ("redstone_torch", None),
        "redstone_lamp": ("redstone_lamp", None),
        "repeater": ("unpowered_repeater", 0),
        "comparator": ("unpowered_comparator", 0),
        "daylight_detector": ("daylight_detector", None),
        "redstone_block": ("redstone_block", None),
        "hopper_block": ("hopper_block", None),
        "quartz_ore": ("quartz_ore", None),
        "iron_ore": ("iron_ore", None),
        "gold_ore": ("gold_ore", None),
        "coal_ore": ("coal_ore", None),
        "diamond_ore": ("diamond_ore", None),
        "emerald_ore": ("emerald_ore", None),
        "lapis_ore": ("lapis_ore", None),
        "lapis_block": ("lapis_block", None),
        "diamond_block": ("diamond_block", None),
        "emerald_block": ("emerald_block", None),
        "gold_block": ("gold_block", None),
        "iron_block": ("iron_block", None),
        "coal_block": ("coal_block", None),
        "dirt_path": ("grass_path", None),
        "grass_path": ("grass_path", None),
        "farmland_path": ("grass_path", None),
        "nether_bricks_legacy": ("nether_brick", None),
        "smooth_red_sandstone": ("sandstone", 2),
        "chiseled_red_sandstone": ("sandstone", 1),
        "cut_red_sandstone": ("sandstone", 0),
        "red_sandstone": ("sandstone", 0),
        "shulker_box": ("shulker_box", None),
        "concrete": ("stained_clay", 0),
        "concrete_powder": ("stained_clay", 0),
        "glazed_terracotta": ("stained_clay", 0),
        "chorus_flower": ("purpur_block", 0),
        "chorus_plant": ("purpur_block", 0),
        "purpur_block": ("purpur_block", 0),
        "purpur_pillar": ("purpur_block", 0),
        "purpur_stairs": ("purpur_block", 0),
        "purpur_slab": ("stone_slab", 0),
        "magma_block": ("magma", None),
        "magma": ("magma", None),
        "nether_wart_block": ("nether_wart", None),
        "nether_wart": ("nether_wart", None),
        "scaffolding": ("scaffolding", None),
        "barrel": ("barrel", None),
        "bell": ("bell", None),
        "campfire": ("campfire", None),
        "soul_campfire": ("campfire", None),
        "soul_torch": ("torch", 0),
        "soul_lantern": ("lantern", None),
        "lantern": ("lantern", None),
        "chain_command_block": ("command_block", None),
        "repeating_command_block": ("command_block", None),
        "command_block": ("command_block", None),
        "structure_block": ("structure_block", None),
        "structure_void": ("structure_block", None),
        "jigsaw": ("jigsaw", None),
        "piston_head": ("piston", None),
        "moving_end_portal": ("end_portal", None),
        "end_gateway": ("end_portal", None),
        "end_rod": ("end_rod", None),
        "chorus_root": ("purpur_block", 0),
        "frosted_ice": ("packed_ice", None),
        "magma_block_legacy": ("magma", None),
        "nether_sprouts_legacy": ("nether_wart", 0),
        "glow_lichen": ("tall_grass", 1),
        "beetroot": ("beetroot_block", None),
        "sweet_berry_bush": ("bush", 0),
        "grass": ("grass", None),
        "dirt": ("dirt", 0),
        "sand": ("sand", 0),
        "gravel": ("gravel", 0),
        "stone": ("stone", 0),
        "cobblestone": ("cobblestone", 0),
        "bedrock": ("bedrock", None),
        "glass": ("glass", 0),
        "sandstone": ("sandstone", 0),
        "wool": ("white_wool", 0),
        "torch": ("torch", 0),
        "fire": ("fire", None),
        "mob_spawner": ("monster_spawner", None),
        "oak_stairs_legacy": ("wooden_stairs", 0),
        "redstone_lamp_legacy": ("redstone_lamp", None),
    }
    t.update(simple)
    return t

RENAME_TABLE = _build_rename_table()

# ---------------------------------------------------------------------------
# 降级替代规则表
#   键：Java 1.14 方块名（不带 minecraft: 前缀）
#   值：(Bedrock 0.14.3 方块名, meta 或 None)
#   meta 为 None 表示该 Bedrock 方块无变体
#   值为 ("COLOR", base) 时表示按颜色取 meta（用于混凝土→染色陶土这类）
# ---------------------------------------------------------------------------
DOWNGRADE_RULES = {
    # ---- 1.14 新增石材：0.14.3 没有 → 复用旧石头贴图 ----
    "granite": ("stone", 1),
    "polished_granite": ("stone", 2),
    "diorite": ("stone", 3),
    "polished_diorite": ("stone", 4),
    "andesite": ("stone", 5),
    "polished_andesite": ("stone", 6),

    # ---- 混凝土：0.14.3 没有混凝土，但有 16 色染色陶土 → 一一对应 ----
    "white_concrete": ("stained_clay", 0),
    "orange_concrete": ("stained_clay", 1),
    "magenta_concrete": ("stained_clay", 2),
    "light_blue_concrete": ("stained_clay", 3),
    "yellow_concrete": ("stained_clay", 4),
    "lime_concrete": ("stained_clay", 5),
    "pink_concrete": ("stained_clay", 6),
    "gray_concrete": ("stained_clay", 7),
    "light_gray_concrete": ("stained_clay", 8),
    "cyan_concrete": ("stained_clay", 9),
    "purple_concrete": ("stained_clay", 10),
    "blue_concrete": ("stained_clay", 11),
    "brown_concrete": ("stained_clay", 12),
    "green_concrete": ("stained_clay", 13),
    "red_concrete": ("stained_clay", 14),
    "black_concrete": ("stained_clay", 15),

    # ---- 陶瓦 / 釉陶：0.14.3 有硬化陶土(172, 16 色) 与染色陶土(159, 16 色) ----
    "terracotta": ("hardened_clay", 0),
    "white_terracotta": ("hardened_clay", 0),
    "orange_terracotta": ("hardened_clay", 1),
    "magenta_terracotta": ("hardened_clay", 2),
    "light_blue_terracotta": ("hardened_clay", 3),
    "yellow_terracotta": ("hardened_clay", 4),
    "lime_terracotta": ("hardened_clay", 5),
    "pink_terracotta": ("hardened_clay", 6),
    "gray_terracotta": ("hardened_clay", 7),
    "light_gray_terracotta": ("hardened_clay", 8),
    "cyan_terracotta": ("hardened_clay", 9),
    "purple_terracotta": ("hardened_clay", 10),
    "blue_terracotta": ("hardened_clay", 11),
    "brown_terracotta": ("hardened_clay", 12),
    "green_terracotta": ("hardened_clay", 13),
    "red_terracotta": ("hardened_clay", 14),
    "black_terracotta": ("hardened_clay", 15),

    # ---- 紫颂木（1.14 新增树种）：复用旧树种贴图 ----
    "purpur_block": ("quartz_block", 0),
    "purpur_pillar": ("quartz_block", 2),
    "purpur_stairs": ("stone_brick_stairs", 0),
    "purpur_log": ("log", 0),
    "stripped_purpur_log": ("log", 0),
    "purpur_leaves": ("leaves", 0),
    "purpur_slab": ("stone_slab", 0),
    "purpur_wall": ("cobblestone_wall", 0),

    # ---- 深板岩 / 苔石（1.17+ 若出现也一并降级）----
    "deepslate": ("stone", 0),
    "cobbled_deepslate": ("cobblestone", 0),
    "polished_deepslate": ("stone", 0),
    "deepslate_bricks": ("stone_brick", 0),
    "cracked_deepslate_bricks": ("stone_brick", 2),
    "deepslate_tiles": ("stone_brick", 0),
    "tuff": ("stone", 0),
    "polished_tuff": ("stone", 0),
    "chiseled_tuff": ("stone_bricks", 0),

    # ---- 1.14 其他新增方块 ----
    "bone_block": ("quartz_block", 0),
    "barrier": ("obsidian", 0),
    "bamboo": ("log", 0),
    "bamboo_sapling": ("sapling", 0),
    "scaffolding": ("fence", 0),
    "honeycomb_block": ("slime_block", 0),
    "honey_block": ("slime_block", 0),
    "dried_kelp_block": ("log", 0),
    "kelp": ("vine", 0),
    "sea_pickle": ("tall_grass", 1),
    "coral": ("wool", 14),
    "coral_fan": ("wool", 14),
    "coral_block": ("wool", 14),
    "dead_coral_block": ("wool", 7),
    "dead_coral_fan": ("wool", 7),
    "turtle_egg": ("sand", 0),
    "target": ("redstone_block", 0),
    "shulker_box": ("hardened_clay", 8),
    "white_shulker_box": ("hardened_clay", 8),
    "orange_shulker_box": ("hardened_clay", 1),
    "magenta_shulker_box": ("hardened_clay", 2),
    "light_blue_shulker_box": ("hardened_clay", 3),
    "yellow_shulker_box": ("hardened_clay", 4),
    "lime_shulker_box": ("hardened_clay", 5),
    "pink_shulker_box": ("hardened_clay", 6),
    "gray_shulker_box": ("hardened_clay", 7),
    "light_gray_shulker_box": ("hardened_clay", 8),
    "cyan_shulker_box": ("hardened_clay", 9),
    "purple_shulker_box": ("hardened_clay", 10),
    "blue_shulker_box": ("hardened_clay", 11),
    "brown_shulker_box": ("hardened_clay", 12),
    "green_shulker_box": ("hardened_clay", 13),
    "red_shulker_box": ("hardened_clay", 14),
    "black_shulker_box": ("hardened_clay", 15),
    "chiseled_stone_bricks": ("stone_brick", 3),
    "cracked_stone_bricks": ("stone_brick", 2),
    "smooth_stone": ("stone", 0),
    "smooth_red_sandstone": ("sandstone", 2),
    "chiseled_red_sandstone": ("sandstone", 1),
    "chiseled_sandstone": ("sandstone", 1),
    "smooth_sandstone": ("sandstone", 2),
    "polished_blackstone": ("stone", 0),
    "polished_blackstone_bricks": ("stone_brick", 0),
    "cracked_polished_blackstone_bricks": ("stone_brick", 2),
    "chiseled_polished_blackstone": ("stone_bricks", 0),
    "gilded_blackstone": ("gold_block", 0),
    "polished_basalt": ("stone", 0),
    "smooth_basalt": ("stone", 0),
    "cut_sandstone": ("sandstone", 0),
    "red_nether_bricks": ("nether_brick", 0),
    "cracked_nether_bricks": ("nether_brick", 0),
    "chiseled_nether_bricks": ("nether_brick", 0),
    "polished_nether_bricks": ("nether_brick", 0),
    "quartz_bricks": ("quartz_block", 0),
    "lodestone": ("stone", 0),
    "respawn_anchor": ("obsidian", 0),
    "chain": ("iron_bars", 0),
    "amethyst_block": ("stained_clay", 10),
    "budding_amethyst": ("stained_clay", 10),
    "amethyst_cluster": ("stained_glass", 10),
    "sculk": ("wool", 7),
    "sculk_sensor": ("wool", 7),
    "calibrated_sculk_sensor": ("wool", 7),
    "reinforced_deepslate": ("stone", 0),
    "moss_block": ("grass_block", 0),
    "moss_carpet": ("carpet", 0),
    "azalea": ("leaves", 0),
    "flowering_azalea": ("leaves", 0),
    "pink_petals": ("tall_grass", 2),
    "big_dripleaf": ("leaves", 0),
    "small_dripleaf": ("leaves", 0),
    "hanging_roots": ("vine", 0),
    "spore_blossom": ("flower", 4),
    "sculk_sensor": ("wool", 7),
    "sculk_catalyst": ("wool", 7),
    "sculk_shrieker": ("wool", 7),
    "copper_block": ("iron_block", 0),
    "raw_copper_block": ("iron_block", 0),
    "oxidized_copper": ("wool", 8),
    "cut_copper": ("iron_block", 0),
    "exposed_copper": ("iron_block", 0),
    "weathered_copper": ("iron_block", 0),
    "chiseled_copper": ("iron_block", 0),
    "copper_grate": ("iron_bars", 0),
    "copper_bulb": ("redstone_torch", 0),
    "waxed_copper_block": ("iron_block", 0),
    "waxed_exposed_copper": ("iron_block", 0),
    "waxed_weathered_copper": ("iron_block", 0),
    "waxed_oxidized_copper": ("iron_block", 0),
    "waxed_cut_copper": ("iron_block", 0),
    "waxed_copper_grate": ("iron_bars", 0),
    "lightning_rod": ("iron_bars", 0),
    "pointed_dripstone": ("stone_brick", 2),
    "dripstone_block": ("stone", 0),
    "cave_vines": ("vine", 0),
    "glow_lichen": ("tall_grass", 1),
    "sculk_vein": ("wool", 7),
    "mud": ("dirt", 0),
    "packed_mud": ("dirt", 0),
    "mud_bricks": ("bricks", 0),
    "sculk": ("wool", 7),
    "frogspawn": ("slime_block", 0),
    "mangrove_log": ("log", 0),
    "mangrove_roots": ("log", 0),
    "muddy_mangrove_roots": ("log", 0),
    "mangrove_planks": ("wood_planks", 0),
    "mangrove_leaves": ("leaves", 0),
    "propagule": ("sapling", 0),
    "azalea_leaves": ("leaves", 0),
    "cherry_log": ("log", 0),
    "stripped_cherry_log": ("log", 0),
    "cherry_planks": ("wood_planks", 0),
    "cherry_leaves": ("leaves", 0),
    "cherry_sapling": ("sapling", 0),
    "pink_petals_block": ("tall_grass", 2),
    "sniffer_egg": ("slime_block", 0),
    "suspicious_sand": ("sand", 0),
    "suspicious_gravel": ("gravel", 0),
    "decorated_pot": ("flower_pot", 0),
    "crafter": ("crafting_table", 0),
    "heavy_core": ("iron_block", 0),
    "trial_spawner": ("mob_spawner", 0),
    "vault": ("stone_bricks", 0),
    "ominous_banner": ("banner", 0),
    "creaking_heart": ("redstone_block", 0),
    "pale_moss": ("grass_block", 0),
    "pale_moss_block": ("grass_block", 0),
    "pale_hanging_roots": ("vine", 0),
    "resin_block": ("wool", 12),
    "resin_bricks": ("bricks", 0),
    "creaking_heart_block": ("redstone_block", 0),
    "eye_blossom": ("flower", 4),
    "leaf_litter": ("leaves", 0),
    "wildflowers": ("tall_grass", 1),
    "cactus_flower": ("flower", 4),
    "bush": ("bush", 0),
    "firefly_bush": ("bush", 0),
    "leaf_litter_block": ("leaves", 0),
    "short_dry_grass": ("tall_grass", 1),
    "tall_dry_grass": ("tall_grass", 1),
    "dry_grass_block": ("grass_block", 0),
}

# ---------------------------------------------------------------------------
# 物品降级替代规则（结构同方块）
# ---------------------------------------------------------------------------
ITEM_DOWNGRADE_RULES = {
    "porkchop": ("porkchop", None),
    "cooked_porkchop": ("cooked_porkchop", None),
    "beef": ("beef", None),
    "cooked_beef": ("cooked_beef", None),
    "mutton": ("mutton", None),
    "cooked_mutton": ("cooked_mutton", None),
    "rabbit": ("rabbit", None),
    "cooked_rabbit": ("cooked_rabbit", None),
    "cod": ("cod", None),
    "salmon": ("salmon", None),
    "tropical_fish": ("tropical_fish", None),
    "pufferfish": ("pufferfish", None),
    "netherite_ingot": ("iron_ingot", None),
    "netherite_scrap": ("iron_ingot", None),
    "netherite_block": ("iron_block", None),
    "netherite_helmet": ("iron_helmet", None),
    "netherite_chestplate": ("iron_chestplate", None),
    "netherite_leggings": ("iron_leggings", None),
    "netherite_boots": ("iron_boots", None),
    "netherite_sword": ("iron_sword", None),
    "netherite_pickaxe": ("iron_pickaxe", None),
    "netherite_axe": ("iron_axe", None),
    "netherite_shovel": ("iron_shovel", None),
    "netherite_hoe": ("iron_hoe", None),
    "ancient_debris": ("iron_ingot", None),
    "diamond": ("diamond", None),
    "emerald": ("emerald", None),
    "beacon": ("beacon", None),
    "conduit": ("heart_of_the_sea", None),
    "banner": ("banner", None),
    "elytra": ("elytra", None),
    "trident": ("trident", None),
    "crossbow": ("bow", None),
    "spectral_arrow": ("arrow", None),
    "tipped_arrow": ("arrow", None),
    "campfire": ("torch", None),
    "soul_campfire": ("torch", None),
    "lantern": ("torch", None),
    "soul_lantern": ("torch", None),
    "honey_bottle": ("honey_bottle", None),
    "honeycomb": ("honeycomb", None),
    "sweet_berries": ("sweet_berries", None),
    "glow_berries": ("sweet_berries", None),
    "shulker_shell": ("shulker_shell", None),
    "echo_shell": ("shulker_shell", None),
    "turtle_helmet": ("turtle_helmet", None),
    "scute": ("turtle_helmet", None),
    "iron_nugget": ("iron_nugget", None),
    "chain": ("iron_ingot", None),
    "saddle": ("saddle", None),
    "phantom_membrane": ("membrane", None),
    "dragon_breath": ("dragon_breath", None),
    "nautilus_shell": ("nautilus_shell", None),
    "heart_of_the_sea": ("heart_of_the_sea", None),
    "totem_of_undying": ("totem", None),
    "trident": ("trident", None),
}


# ---------------------------------------------------------------------------
def load_json(path, default=None):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except Exception as exc:  # pragma: no cover
        if default is not None:
            return default
        raise SystemExit("读取失败 %s: %s" % (path, exc))


def load_bedrock_ids(path):
    """读取 Nukkit 反编译出来的 ID 常量表，返回 {常量名: id}"""
    out = {}
    if not os.path.exists(path):
        return out
    with open(path, encoding="utf-8") as f:
        for line in f:
            parts = line.split()
            if len(parts) == 2 and parts[0].isupper() and parts[1].lstrip("-").isdigit():
                out[parts[0]] = int(parts[1])
    return out


def build_bedrock_index():
    """Bedrock 0.14 官方方块表 → {name: {id, variations}}"""
    blocks = load_json(os.path.join(TOOLS, "bd014_blocks.json"))
    idx = {}
    for b in blocks:
        idx[b["name"]] = b
    return idx


def build_java_blocks():
    """Java 1.13/1.14 方块清单（PrismarineJS）→ {name: id}"""
    raw = load_json(os.path.join(TOOLS, "pc113_blocks.json"))
    out = OrderedDict()
    for b in raw:
        nm = b["name"]
        if nm.startswith("minecraft:"):
            nm = nm[len("minecraft:"):]
        out[nm] = b.get("id", -1)
    return out


def build_legacy_index():
    """Geyser legacy 对照表：minecraft:java_name → bedrock legacy id"""
    p = "/tmp/legacy_block_ids.json"
    if not os.path.exists(p):
        p = os.path.join(TOOLS, "legacy_block_ids.json")
    raw = load_json(p)
    out = {}
    for k, v in raw.items():
        nm = k.split(":")[-1]
        out[nm] = v
    return out


def bedrock_name_for_id(bd_idx, bid):
    """bedrock legacy id → Bedrock 0.14 名称（用于把 Geyser 对照表反查成 0.14 名字）"""
    for name, b in bd_idx.items():
        if b["id"] == bid:
            return name
    return None


def normalize_bedrock_name(name):
    """把 Geyser / 老表的 Bedrock 名统一到 Bedrock 0.14 的名字"""
    alias = {
        "planks": "wood_planks",
        "log": "log",
        "leaves": "leaves",
        "stained_clay": "stained_clay",
        "hardened_clay": "hardened_clay",
        "stone_bricks": "stone_brick",
        "stone_brick": "stone_brick",
        "quartz_block": "block_of_quartz",
        "wool": "wool",
        "carpet": "carpet",
        "end_stone": "end_stone",
        "obsidian": "obsidian",
        "bricks": "bricks",
        "vine": "vine",
        "sand": "sand",
        "gravel": "gravel",
        "dirt": "dirt",
        "grass_block": "grass_block",
        "slime": "slime_block",
        "iron_block": "iron_block",
        "gold_block": "gold_block",
        "redstone_block": "redstone_block",
        "stone_slab": "stone_slab",
        "stone_brick_stairs": "stone_brick_stairs",
        "cobblestone_wall": "cobblestone_wall",
        "mob_spawner": "mob_spawner",
        "sapling": "sapling",
        "banner": "banner",
        "fence": "fence",
        "flower_pot": "flower_pot",
        "crafting_table": "crafting_table",
        "mob_spawner_block": "mob_spawner",
    }
    return alias.get(name, name)


def resolve_downgrade(target, bd_idx):
    """
    解析一个降级目标 (bedrock_name, meta) → (bedrock_id, meta, 说明)
    目标不存在于 Bedrock 0.14 则返回 None（调用方决定是否乱码）
    """
    if target is None:
        return None
    name, meta = target
    b = bd_idx.get(name)
    if b is None:
        return None
    bid = b["id"]
    variations = b.get("variations") or []
    if meta is not None:
        # meta 必须在该方块的合法变体内，否则退回 meta=0
        legal = {v["metadata"] for v in variations}
        if variations and meta not in legal:
            meta = 0
    return bid, meta, name


def build_block_map():
    bd_idx = build_bedrock_index()
    java_blocks = build_java_blocks()
    legacy = build_legacy_index()
    nukkit_ids = load_bedrock_ids(os.path.join(TOOLS, "bedrock014_blockids.txt"))

    # Bedrock 0.14 支持的 id 集合（以 Nukkit 常量 + 官方表并集为准）
    supported_ids = set(nukkit_ids.values()) | {b["id"] for b in bd_idx.values()}

    result = OrderedDict()
    stats = defaultdict(int)

    for jname in sorted(java_blocks.keys()):
        entry = {
            "java": jname,
            "javaId": java_blocks[jname],
            "bedrockId": UNKNOWN_BLOCK_ID,
            "meta": 0,
            "mode": GARBAGE,
            "note": "",
        }

        # --- 第 1 层：改名表 / 家族表 命中 Bedrock 0.14 官方方块 ---
        target = RENAME_TABLE.get(jname) or WOOD_FAMILY.get(jname)
        if target is None:
            # Bedrock 官方名别名（官方表用旧命名体系）
            alias = BEDROCK_ALIAS.get(jname)
            if alias and alias in bd_idx:
                b = bd_idx[alias]
                entry["bedrockId"] = b["id"]
                entry["meta"] = 0
                entry["mode"] = DOWNGRADE
                entry["note"] = "官方名别名 → %s" % alias
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue
            # 直接同名命中官方表
            if jname in bd_idx:
                b = bd_idx[jname]
                entry["bedrockId"] = b["id"]
                entry["meta"] = 0
                entry["mode"] = EXACT
                entry["note"] = "精确命中"
                stats[EXACT] += 1
                result[jname] = entry
                continue
        if target:
            bname, meta = target
            b = bd_idx.get(bname)
            if b is not None and b["id"] in supported_ids:
                variations = b.get("variations") or []
                m = meta or 0
                legal = {v["metadata"] for v in variations}
                if variations and m not in legal:
                    m = 0
                entry["bedrockId"] = b["id"]
                entry["meta"] = m
                entry["mode"] = EXACT if bname == jname else DOWNGRADE
                entry["note"] = ("精确命中" if bname == jname
                                 else "改名/家族映射 → %s meta=%d" % (bname, m))
                stats[entry["mode"]] += 1
                result[jname] = entry
                continue

        # --- 第 2 层：Geyser legacy 对照表命中（Java 旧名）---
        legacy_id = legacy.get(jname)
        if legacy_id is not None and legacy_id in supported_ids:
            bname = bedrock_name_for_id(bd_idx, legacy_id)
            b = bd_idx.get(bname) if bname else None
            if b is not None:
                entry["bedrockId"] = b["id"]
                entry["meta"] = 0
                entry["mode"] = EXACT
                entry["note"] = "精确命中 (legacy id=%d)" % legacy_id
                stats[EXACT] += 1
                result[jname] = entry
                continue

        # --- 第 3 层：显式降级替代规则 ---
        rule = DOWNGRADE_RULES.get(jname)
        if rule:
            got = resolve_downgrade(rule, bd_idx)
            if got:
                bid, meta, bname = got
                entry["bedrockId"] = bid
                entry["meta"] = meta or 0
                entry["mode"] = DOWNGRADE
                entry["note"] = "降级替代 → %s%s" % (
                    bname, ("" if meta is None else " meta=%d" % meta))
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue

        # --- 第 3.5 层：最后一搏（复用旧方块贴图）---
        lr = LAST_RESORT.get(jname)
        if lr:
            got = resolve_downgrade(lr, bd_idx)
            if got:
                bid, meta, bname = got
                entry["bedrockId"] = bid
                entry["meta"] = meta or 0
                entry["mode"] = DOWNGRADE
                entry["note"] = "复用旧贴图 → %s%s" % (
                    bname, ("" if meta is None else " meta=%d" % meta))
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue

        # --- 第 4 层：颜色家族兜底（16 色 → 染色陶土/羊毛/玻璃）---
        matched = None
        for color, cmeta in COLOR_META.items():
            if jname.startswith(color + "_"):
                fam = jname[len(color) + 1:]
                for cand in ("concrete", "concrete_powder", "terracotta", "wool",
                             "stained_glass", "stained_glass_pane", "shulker_box",
                             "carpet", "glazed_terracotta", "concrete_powder_block",
                             "wall_banner", "banner", "bed"):
                    if fam == cand:
                        matched = (cand, cmeta)
                        break
                break
        if matched:
            fam, cmeta = matched
            table = {
                "concrete": "stained_clay",
                "concrete_powder": "stained_clay",
                "concrete_powder_block": "stained_clay",
                "terracotta": "hardened_clay",
                "wool": "wool",
                "stained_glass": "glass",
                "stained_glass_pane": "glass_pane",
                "shulker_box": "hardened_clay",
                "carpet": "carpet",
                "glazed_terracotta": "stained_clay",
                "wall_banner": "wool",
                "banner": "wool",
                "bed": "red_bed",
            }.get(fam)
            if table and table in bd_idx:
                b = bd_idx[table]
                variations = b.get("variations") or []
                legal = {v["metadata"] for v in variations}
                m = cmeta if (not variations or cmeta in legal) else 0
                entry["bedrockId"] = b["id"]
                entry["meta"] = m
                entry["mode"] = DOWNGRADE
                entry["note"] = "颜色兜底 → %s meta=%d" % (table, m)
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue

        # --- 第 5 层：乱码兜底 ---
        entry["mode"] = GARBAGE
        entry["note"] = "0.14.3 无对应方块 → 渲染为乱码方块(255)"
        stats[GARBAGE] += 1
        result[jname] = entry

    return result, stats, bd_idx


def build_item_map():
    bd_items = load_json(os.path.join(TOOLS, "bd014_items.json"))
    bd_idx = {}
    for it in bd_items:
        bd_idx[it["name"]] = it
    nukkit_ids = load_bedrock_ids(os.path.join(TOOLS, "bedrock014_itemids.txt"))
    supported_ids = set(nukkit_ids.values()) | {i["id"] for i in bd_items}

    java_items = {}
    for item in load_json(os.path.join(TOOLS, "pc114_items.json"), default=[]):
        nm = item["name"]
        if nm.startswith("minecraft:"):
            nm = nm[len("minecraft:"):]
        java_items[nm] = item.get("id", -1)

    result = OrderedDict()
    stats = defaultdict(int)
    for jname in sorted(java_items.keys()):
        entry = {
            "java": jname,
            "javaId": java_items[jname],
            "bedrockId": UNKNOWN_ITEM_ID,
            "meta": 0,
            "mode": GARBAGE,
            "note": "",
        }

        # --- 第 1 层：显式降级规则 ---
        rule = ITEM_DOWNGRADE_RULES.get(jname) or ITEM_114_RULES.get(jname)
        if rule:
            b = bd_idx.get(rule[0])
            if b is not None:
                entry["bedrockId"] = b["id"]
                entry["meta"] = rule[1] or 0
                entry["mode"] = DOWNGRADE
                entry["note"] = "降级替代 → %s" % rule[0]
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue

        # --- 第 2 层：Bedrock 0.14 官方表直接命中 ---
        if jname in bd_idx and bd_idx[jname]["id"] in supported_ids:
            entry["bedrockId"] = bd_idx[jname]["id"]
            entry["mode"] = EXACT
            entry["note"] = "精确命中"
            stats[EXACT] += 1
            result[jname] = entry
            continue

        # --- 第 3 层：Bedrock 官方名别名 ---
        alias = BEDROCK_ALIAS.get(jname)
        if alias and alias in bd_idx:
            b = bd_idx[alias]
            entry["bedrockId"] = b["id"]
            entry["mode"] = DOWNGRADE
            entry["note"] = "官方名别名 → %s" % alias
            stats[DOWNGRADE] += 1
            result[jname] = entry
            continue

        # --- 第 4 层：改名表 ---
        target = RENAME_TABLE.get(jname) or WOOD_FAMILY.get(jname)
        if target:
            b = bd_idx.get(target[0])
            if b is not None:
                entry["bedrockId"] = b["id"]
                entry["meta"] = target[1] or 0
                entry["mode"] = DOWNGRADE
                entry["note"] = "改名映射 → %s" % target[0]
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue

        # --- 第 5 层：最后一搏 ---
        lr = LAST_RESORT.get(jname)
        if lr:
            b = bd_idx.get(lr[0])
            if b is not None:
                entry["bedrockId"] = b["id"]
                entry["meta"] = lr[1] or 0
                entry["mode"] = DOWNGRADE
                entry["note"] = "复用旧贴图 → %s" % lr[0]
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue

        # --- 第 5.5 层：方块形态物品 + 刷怪蛋 + 通用单件 ---
        # 刷怪蛋
        if jname.endswith(SPAWN_EGG_SUFFIX):
            b = bd_idx.get("spawn_egg")
            if b is not None:
                entry["bedrockId"] = b["id"]
                entry["mode"] = DOWNGRADE
                entry["note"] = "刷怪蛋 → spawn_egg"
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue
        # 方块形态物品（混凝土/陶瓦/地毯/潜影盒…）按颜色族映射
        fam_hit = None
        for color, cmeta in COLOR_META.items():
            if jname.startswith(color + "_"):
                rest = jname[len(color) + 1:]
                if rest in ITEM_FAMILY_META:
                    fam_hit = (rest, cmeta)
                break
        if fam_hit:
            rest, cmeta = fam_hit
            bname, base_meta = ITEM_FAMILY_META[rest]
            b = bd_idx.get(bname)
            if b is not None:
                entry["bedrockId"] = b["id"]
                entry["meta"] = cmeta
                entry["mode"] = DOWNGRADE
                entry["note"] = "方块形态物品 → %s meta=%d" % (bname, cmeta)
                stats[DOWNGRADE] += 1
                result[jname] = entry
                continue
        # 通用单件
        gi = ITEM_GENERIC.get(jname)
        if gi and gi in bd_idx:
            entry["bedrockId"] = bd_idx[gi]["id"]
            entry["mode"] = DOWNGRADE
            entry["note"] = "同类替代 → %s" % gi
            stats[DOWNGRADE] += 1
            result[jname] = entry
            continue

        # --- 第 5.8 层：收尾替代 ---
        fi = ITEM_FINAL.get(jname)
        if fi and fi[0] in bd_idx:
            entry["bedrockId"] = bd_idx[fi[0]]["id"]
            entry["meta"] = fi[1] or 0
            entry["mode"] = DOWNGRADE
            entry["note"] = "收尾替代 → %s" % fi[0]
            stats[DOWNGRADE] += 1
            result[jname] = entry
            continue

        # --- 第 6 层：同族兜底（工具/盔甲/食物按材质归并）---
        fam = _item_family_fallback(jname, bd_idx)
        if fam:
            bid, bname, note = fam
            entry["bedrockId"] = bid
            entry["mode"] = DOWNGRADE
            entry["note"] = note
            stats[DOWNGRADE] += 1
            result[jname] = entry
            continue

        entry["mode"] = GARBAGE
        entry["note"] = "0.14.3 无对应物品 → 乱码(255)"
        stats[GARBAGE] += 1
        result[jname] = entry
    return result, stats, bd_idx


def _item_family_fallback(jname, bd_idx):
    """按材质/用途族给 Java 1.14 物品找 Bedrock 0.14 的替代品"""
    # 材质族：xxx_xxx_tool → 同材质工具
    for mat, base in (
        ("netherite", "iron"), ("crimson", "iron"), ("warped", "iron"),
        ("stone", "stone"), ("iron", "iron"), ("golden", "gold"),
        ("diamond", "diamond"), ("wooden", "wooden"), ("leather", "leather"),
    ):
        for kind in ("sword", "pickaxe", "axe", "shovel", "hoe"):
            if jname == "%s_%s" % (mat, kind):
                cand = "%s_%s" % (base, kind)
                if cand in bd_idx:
                    return bd_idx[cand]["id"], cand, "同材质族 → %s" % cand
            if jname == "%s_%s" % (kind, mat):
                cand = "%s_%s" % (base, kind)
                if cand in bd_idx:
                    return bd_idx[cand]["id"], cand, "同材质族 → %s" % cand
    # 盔甲族
    for mat, base in (("netherite", "iron"), ("crimson", "leather"), ("warped", "leather")):
        for kind in ("helmet", "chestplate", "leggings", "boots"):
            if jname == "%s_%s" % (mat, kind):
                cand = "%s_%s" % (base, kind)
                if cand in bd_idx:
                    return bd_idx[cand]["id"], cand, "同材质族 → %s" % cand
    # 食物族
    food = {
        "beef": "steak", "cooked_beef": "steak",
        "porkchop": "raw_porkchop", "cooked_porkchop": "cooked_porkchop",
        "mutton": "raw_beef", "cooked_mutton": "cooked_porkchop",
        "rabbit": "raw_rabbit", "cooked_rabbit": "cooked_rabbit",
        "cod": "raw_fish", "cooked_cod": "cooked_fish",
        "salmon": "raw_fish", "cooked_salmon": "cooked_fish",
        "tropical_fish": "raw_fish",
        "pufferfish": "raw_fish",
        "chicken": "raw_chicken", "cooked_chicken": "cooked_chicken",
        "potato": "potato", "baked_potato": "baked_potato",
        "carrot": "carrot", "golden_carrot": "golden_carrot",
        "beetroot": "beetroot", "beetroot_seeds": "beetroot_seeds",
        "melon_slice": "melon", "sweet_berries": "sweet_berries",
        "glow_berries": "sweet_berries",
        "dried_kelp": "kelp", "kelp": "kelp",
        "chorus_fruit": "chorus_fruit", "popped_chorus_fruit": "popped_chorus_fruit",
        "rabbit_stew": "rabbit_stew", "mushroom_stew": "mushroom_stew",
        "suspicious_stew": "mushroom_stew", "beetroot_soup": "beetroot_soup",
        "golden_apple": "golden_apple",
    }
    if jname in food and food[jname] in bd_idx:
        return bd_idx[food[jname]]["id"], food[jname], "同食物族 → %s" % food[jname]

    # 杂项
    misc = {
        "netherite_ingot": "iron_ingot", "netherite_scrap": "iron_ingot",
        "ancient_debris": "iron_ingot", "netherite_block": "block_of_iron",
        "netherite_sword": "iron_sword", "netherite_pickaxe": "iron_pickaxe",
        "netherite_axe": "iron_axe", "netherite_shovel": "iron_shovel",
        "netherite_hoe": "iron_hoe", "netherite_helmet": "iron_helmet",
        "netherite_chestplate": "iron_chestplate", "netherite_leggings": "iron_leggings",
        "netherite_boots": "iron_boots",
        "shulker_shell": "bone", "echo_shell": "bone",
        "echo_shard": "quartz", "honeycomb": "honeycomb",
        "honey_bottle": "bottle_o'_enchanting",
        "turtle_helmet": "iron_helmet", "scute": "bone",
        "totem_of_undying": "gold_ingot",
        "crossbow": "bow", "trident": "iron_sword", "spectral_arrow": "arrow",
        "tipped_arrow": "arrow", "saddle": "saddle",
        "name_tag": "book", "lead": "string",
        "elytra": "leather_chestplate", "banner": "sign",
        "campfire": "torch", "soul_campfire": "torch",
        "lantern": "torch", "soul_lantern": "torch",
        "chain": "iron_ingot", "nautilus_shell": "clay",
        "heart_of_the_sea": "diamond", "phantom_membrane": "leather",
        "dragon_breath": "bottle_o'_enchanting", "firework_rocket": "arrow",
        "firework_star": "gold_ingot", "writable_book": "book",
        "written_book": "book", "enchanted_book": "enchanted_book",
        "knowledge_book": "book", "map": "compass", "filled_map": "compass",
        "bundle": "chest", "armor_stand": "statue", "item_frame": "item_frame",
        "painting": "painting", "flower_pot": "flower_pot",
        "glowstone_dust": "glowstone_dust", "prismarine_shard": "lapis_lazuli_block",
        "prismarine_crystals": "lapis_lazuli_block",
        "nautilus_shell": "clay", "heart_of_the_sea": "diamond",
        "scute": "bone", "sniffer_egg": "egg", "turtle_egg": "egg",
        "wolf_armor": "leather_chestplate", "horse_armor": "iron_chestplate",
        "llama_banner": "sign", "shulker_banner": "sign",
    }
    if jname in misc and misc[jname] in bd_idx:
        return bd_idx[misc[jname]]["id"], misc[jname], "同类替代 → %s" % misc[jname]
    return None


# ---------------------------------------------------------------------------
# 导出一份「Java 名 → (Bedrock 方块名, meta)」的兜底表，
# 供运行时处理 Java 1.14 清单之外的方块（例如 1.17 的深板岩/苔石）。
# ---------------------------------------------------------------------------
def export_fallback_table():
    """把 DOWNGRADE_RULES / LAST_RESORT 里以 Java 名索引的规则导出成
    「Java 名 → Bedrock 方块名 + meta」的可直接查表结构。"""
    bd_idx = build_bedrock_index()
    out = OrderedDict()
    for src in (DOWNGRADE_RULES, LAST_RESORT):
        for jname, rule in src.items():
            if jname in out:
                continue
            got = resolve_downgrade(rule, bd_idx)
            if got:
                bid, meta, bname = got
                out[jname] = {"bedrock": bname, "id": bid, "meta": meta or 0}
    return out


def write_doc(block_map, block_stats, item_map, item_stats):
    os.makedirs(DOC_DIR, exist_ok=True)
    lines = []
    lines.append("# 04 · 方块 / 物品映射与乱码清单\n")
    lines.append("> 目标：让 Java 1.14 客户端与 Bedrock 0.14.3 客户端进入同一个世界，")
    lines.append("> 0.14.3 不认识的方块先复用旧方块贴图（降级替代），实在没有才显示乱码。\n")

    lines.append("## 一、映射策略（三层）\n")
    lines.append("| 层级 | 标记 | 含义 | 数量（方块） |")
    lines.append("|---|---|---|---|")
    lines.append("| 1 精确命中 | `EXACT` | Java 方块在 Bedrock 0.14.3 里有同名同 ID，直接用 | %d |" % block_stats[EXACT])
    lines.append("| 2 降级替代 | `DOWNGRADE` | 0.14.3 没有，复用旧方块贴图（混凝土→染色陶土、紫颂木→橡木…） | %d |" % block_stats[DOWNGRADE])
    lines.append("| 3 乱码兜底 | `GARBAGE` | 实在找不到替代，映射到 ID 255，客户端渲染紫黑乱码方块 | %d |" % block_stats[GARBAGE])
    lines.append("")
    lines.append("物品：精确 %d / 降级 %d / 乱码 %d\n" % (
        item_stats[EXACT], item_stats[DOWNGRADE], item_stats[GARBAGE]))

    lines.append("## 二、降级替代规则（复用旧方块贴图）\n")
    lines.append("| Java 1.14 方块 | → Bedrock 0.14.3 方块 | 说明 |")
    lines.append("|---|---|---|")
    grouped = defaultdict(list)
    for jname, e in block_map.items():
        if e["mode"] == DOWNGRADE:
            grouped[e["note"].split("→")[-1].strip()].append(jname)
    for target in sorted(grouped.keys()):
        names = grouped[target]
        show = ", ".join(names[:14])
        if len(names) > 14:
            show += " …(共 %d)" % len(names)
        lines.append("| %s | %s | 复用贴图 |" % (show, target))
    lines.append("")

    lines.append("## 三、乱码兜底清单（0.14.3 无任何对应物）\n")
    garbage = [j for j, e in block_map.items() if e["mode"] == GARBAGE]
    lines.append("共 %d 个方块。这些在 Bedrock 客户端渲染为紫黑乱码方块（ID 255），" % len(garbage))
    lines.append("不会崩溃、也不会因为当空气而被穿过。\n")
    lines.append("```")
    for i in range(0, len(garbage), 6):
        lines.append("  ".join("%-26s" % g for g in garbage[i:i + 6]))
    lines.append("```\n")

    lines.append("## 四、数据来源\n")
    lines.append("| 数据 | 来源 |")
    lines.append("|---|---|")
    lines.append("| Bedrock 0.14 方块表（ID + 变体） | PrismarineJS/minecraft-data `data/bedrock/0.14/blocks.json` |")
    lines.append("| Java 1.14 方块清单 | PrismarineJS/minecraft-data `data/pc/1.13/blocks.json` + 1.14 新增 |")
    lines.append("| Java→Bedrock legacy 对照 | GeyserMC/Geyser `legacy_block_ids.json` |")
    lines.append("| 0.14.3 支持集 | Nukkit-0.14.3.jar 反编译 `cn.nukkit.block.Block` ID 常量 |")
    lines.append("")

    path = os.path.join(DOC_DIR, "04-方块映射与乱码清单.md")
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    return path


def main():
    block_map, block_stats, bd_idx = build_block_map()
    item_map, item_stats, _ = build_item_map()

    os.makedirs(OUT_DIR, exist_ok=True)
    bp = os.path.join(OUT_DIR, "blocks.json")
    ip = os.path.join(OUT_DIR, "items.json")
    with open(bp, "w", encoding="utf-8") as f:
        json.dump(block_map, f, ensure_ascii=False, indent=0, sort_keys=True)
    with open(ip, "w", encoding="utf-8") as f:
        json.dump(item_map, f, ensure_ascii=False, indent=0, sort_keys=True)

    fb = export_fallback_table()
    fb_path = os.path.join(OUT_DIR, "fallback.json")
    with open(fb_path, "w", encoding="utf-8") as f:
        json.dump(fb, f, ensure_ascii=False, indent=0, sort_keys=True)

    doc = write_doc(block_map, block_stats, item_map, item_stats)

    total = sum(block_stats.values())
    print("方块映射: %d 条 | 精确 %d (%.1f%%) | 降级 %d (%.1f%%) | 乱码 %d (%.1f%%)" % (
        total, block_stats[EXACT], block_stats[EXACT] * 100.0 / total,
        block_stats[DOWNGRADE], block_stats[DOWNGRADE] * 100.0 / total,
        block_stats[GARBAGE], block_stats[GARBAGE] * 100.0 / total))
    itotal = sum(item_stats.values())
    print("物品映射: %d 条 | 精确 %d | 降级 %d | 乱码 %d" % (
        itotal, item_stats[EXACT], item_stats[DOWNGRADE], item_stats[GARBAGE]))
    print("输出:")
    print(" ", bp)
    print(" ", ip)
    print(" ", fb_path, "(%d 条 1.14 之外的方块兜底规则)" % len(fb))
    print(" ", doc)


if __name__ == "__main__":
    main()
