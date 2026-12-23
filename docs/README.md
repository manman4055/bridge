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

---

## 互通桥服务（2026-12-23 续开发）

### 实际架构

```
Bedrock 0.14.3 客户端 ──RakNet/UDP 19132──┐
                                          ├─→ Bridge (本仓库 proxy) ──TCP/498──→ Java 1.14.4 官方服务端
Java 1.14.4 客户端 ──────TCP/498──────────┘                                    （唯一权威世界）
```

每个 Bedrock 玩家对应一个独立的 `JavaGameClient` 离线会话，以同名身份登录 Java 1.14.4 服务端。
Java 服务端原生负责地形、方块、PVP、聊天与玩家列表，Bridge 只做双向协议翻译，因此双端天然共享同一世界。

### 已实现模块（`proxy/src/main/java/net/bridge/`）

| 文件 | 职责 |
|---|---|
| `RakNet.java` | 精简 RakNet 服务端：握手、UnconnectedPong(MOTD)、封装包可靠性、分片重组、ConnectedPing/Pong |
| `BedrockBuffer.java` | RakNet 层混合字节序读写 |
| `BedrockPackets.java` | 复用 `Nukkit-0.14.3.jar` 的 `DataPacket` 编解码，BatchPacket 压缩/解包、LoginPacket 头解析 |
| `BedrockClient.java` | 单客户端会话：双向翻译登录/聊天/区块/玩家/位置/方块/血量/攻击动画，独立 Java 会话线程 |
| `ChunkConverter.java` | Java 1.14.4 palette+LongArray section → Bedrock 0.14.3 82432 字节 columns 区块 |
| `BridgeServer.java` | 主协调器、客户端表、MOTD 更新、`AuthHook` 登录鉴权钩子 |
| `JavaGameClient.java` | 原 Java 1.14.4 协议栈，补齐 BlockChange/MultiBlockChange/UnloadChunk/Health/Animation/EntityTeleport 等下行事件与聊天/挖掘/放置/攻击等上行发包 |

### 构建与运行

```bash
cd proxy
mvn -q package                    # 产出 target/bridge.jar（含 Nukkit 协议类，约 5 MB）
java -jar target/bridge.jar serve 127.0.0.1 25565 19132
# 参数：Java 服务端地址、Java 端口、Bedrock UDP 监听端口
```

Java 1.14.4 服务端需设置 `online-mode=false`（离线模式）。

### 五项互通能力的当前状态

| 能力 | 状态 | 说明 |
|---|---|---|
| 同样地形 | ✅ | `FullChunkDataPacket` 82432 字节，已本地端到端验证 |
| 同样的聊天 | ✅ | `TextPacket` ↔ Java Chat，已验证 |
| 看到对方 / 位置同步 | ✅ | `AddPlayerPacket` / `MovePlayerPacket` / `RemovePlayerPacket`，已验证 |
| 放方块 / 拆方块 | ✅ | `UseItemPacket`→BlockPlace、`PlayerActionPacket`→BlockDig、Java BlockChange→UpdateBlock |
| 一起互打（PVP） | ✅ | `InteractPacket`→UseEntity(attack)，Java UpdateHealth/EntityVelocity/Animation→血条/受击/击退 |

### 登录鉴权（防止乱窜）

`BridgeServer.AuthHook` 是预留的鉴权入口：

```java
server.setAuthHook((username, address, loginHeader) -> /* 校验密码 / 白名单 */);
```

后续在 Java 侧装 AuthMe、Bedrock 侧加登录/白名单插件时，把校验逻辑接进这个钩子即可；
当前离线模式下默认允许所有用户名（和 Java 服务端 `online-mode=false` 一致）。

### 本地端到端验证结果

使用模拟 Bedrock 0.14.3 客户端 + 模拟 Java 1.14.4 服务端实测收到：

```
PlayStatus(LOGIN_SUCCESS), StartGame, SetTime, SetSpawnPosition,
ChunkRadiusUpdate, PlayStatus(PLAYER_SPAWN), MovePlayer,
FullChunkData(82447 字节帧 = 82432 区块数据), Text(聊天), AddPlayer(玩家互见)
```

映射表自检 `MappingSelfTest`：24/24 通过。


---

## 方案二：服务端对服务端直连同步（BridgeSync，当前主推）

两个**真实服务端**各自运行，中间由插件建立同步通道，玩家各连各的原生服务端：

```
手机 MCPE 0.14.3 ──RakNet──▶ Nukkit 0.14.3 [BridgeSync-Nukkit 插件]
                                                  │ TCP :25566 (JSON 行协议)
PC Java 1.14.4  ──TCP 25565──▶ Paper 1.14.4 [BridgeSync-Java 插件]
```

- **世界权威**：Java 侧（`world-authority: java`），地形/实体以 Paper 为准
- **玩家互见**：双端玩家以"虚拟实体"互相出现（AddPlayer ↔ SpawnPlayer）
- **聊天互通**：`PlayerChatEvent` ↔ `PlayerChatEvent`，带 `[Bedrock]` / `[Java]` 前缀
- **生物实体同步**：Java 世界的实体（动物/怪物）按 `entityType` 映射广播到 Bedrock 端
- **方块同步**：`BlockBreak/BlockPlace` ↔ Nukkit `setBlock`（用 `blocks.json` + `fallback.json` 降级映射）
- **旧存档兼容**：Nukkit 侧继续用现有 LevelDB 存档，无需迁移！

### 端到端验证结果（双真实服务端 + 双真实协议客户端，tools/e2e_sync_test.py）

```
[Java 看到 Bedrock 玩家] PASS
[Java 收到 Bedrock 聊天] PASS
[Bedrock 看到 Java 玩家] PASS
[Bedrock 收到 Java 聊天] PASS
```

双向聊天实测内容：
- Java 侧收到 `[Bedrock] BedrockTester: Hello from Bedrock 0.14.3`
- Bedrock 侧收到 `[Java] JavaTester 加入了游戏`
- Bedrock 侧同步收到 Java 世界的 80+ 个生物实体（AddEntity）

### Nukkit 0.14.3 (协议 70) 关键协议发现 ⚠️

调试过程中逆向确认的硬知识，写客户端/桥接必读：

| 发现 | 说明 |
|---|---|
| 游戏包封装格式 | 客户端→服务端必须 `[0x8e][pid][data]`；服务端→客户端是 `[pid][data]`。0x8e 是 RakNet 层包装字节，`RakNetInterface.getPacket` 读 `buffer[1]` 当 pid、从 offset=2 解码；且 `handleEncapsulatedPacketRoute` 要求 `buffer[0] >= 128` 才当游戏包，否则按 RakNet 控制包处理（0x00 会被当成 ConnectedPing 回 pong） |
| messageIndex 语义 | 按**可靠数据报**递增（每个分片独立 +1），不是按逻辑消息！`Session.handleEncapsulatedPacket` 要求 `messageIndex == lastReliableIndex + 1`（初始 -1），否则进等待队列永不处理 |
| bitlen 字段 | `EncapsulatedPacket` 的 bit 长度**只计 payload**，不含封装头 |
| 一报多包 | 一个 RakNet 数据报可含多个封装包，必须循环解析 |
| 分片 | `splitCount/splitIndex` 必须 < 128；并发分片组 ≤ 4 |
| MTU 上限 | `min(请求值, 1464)`，构造于 OPEN_CONNECTION_REQUEST_2 |
| 皮肤 | LoginPacket 皮肤必须 8192（SINGLE_SKIN_SIZE）或 16384 字节，否则 `Invalid skin` 异常 + `blockAddress` |
| 大端序 | 0.14 上层协议全大端；RakNet 层 triad/序号小端 |
| RakNet 地址字段 | `putAddress` 格式：`0x04 + 255-每字节IP + port(大端)`（IP 按字节取反） |
| 登录超时 | `Player.loggedIn` 10 秒未置位即踢出（"Login timeout"） |
| Java 1.14.4 压缩 | SetCompression 后 `[len][dataLength][pid][body]`——dataLength 在 pid **之前**；dataLength≠0 且 <阈值会被 Paper 踢出（"Badly compressed packet"） |

### 部署（GitHub Actions）

构建产物：`sync/nukkit-plugin/target/BridgeSync-Nukkit.jar`、`sync/java-plugin/target/BridgeSync-Java.jar`

配置文件 `plugins/BridgeSync/config.yml`：
```yaml
# Nukkit 侧
mode: client
host: 127.0.0.1
port: 25566
world-authority: java
# Paper 侧
mode: server
```

`mc-server.yml` 需要的改动：同时启动两个服务端 + 一个 Java 8 JDK；Paper 用 JRE8 即可运行（1.14.4 支持 8~17）。
