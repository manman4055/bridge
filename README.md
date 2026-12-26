# BridgeSync — Nukkit (基岩 0.14.3) ↔ Paper (Java 1.14.4) 互通桥

让 **基岩 0.14.3 客户端** 和 **Java 1.14.4 客户端** 进同一个世界：两边玩家互相可见，
方块、物品、区块、实体全量同步。方块/物品采用三层映射（精确 → 降级替代 → 乱码兜底），
当前数据下 **零乱码**。

## 它是怎么工作的

两个服务端各自跑原生服务端（Paper 1.14.4 + Nukkit 0.14.3），互不改动；
两侧各装一个插件，通过本地 TCP 通道（`127.0.0.1:25566`）互相同步：

- **方块/物品**：三层映射翻译（精确命中 → 降级复用旧贴图 → 乱码兜底，当前兜底数为 0）
- **区块**：Java 端生成后按基岩 0.14.3 的区块格式重编码发给基岩端
- **实体**：位置/外观双向镜像（含防埋处理）
- **聊天/指令**：互通，基岩端可用管理员指令

## 目录结构

```
bridge/
├── sync/                     当前方案：双端插件（Maven 多模块）
│   ├── sync-common/          共享协议与映射（SyncLink / BedrockChunkCodec / IdMapper）
│   ├── java-plugin/          Paper 1.14.4 侧插件（JavaBridge）
│   └── nukkit-plugin/        Nukkit 0.14.3 侧插件（NukkitBridge / BridgeVoidGen / BridgeEnderman）
├── proxy/                    早期方案：独立代理层（协议翻译，已归档但保留可参考）
├── tools/                    映射表生成器、协议数据、E2E 测试脚本
└── docs/                     设计文档（方块映射与乱码清单等）
```

## 主要特性

- 开局出生点突发加载（4x4），之后就近优先、限速补发
- 玩家呆住不动时暂停补发，移动即恢复
- 换维度自动重新武装突发（修复地狱卡加载）
- 实体防埋：只有占满整格的方块才算被埋，半高方块（台阶/栅栏/门/雪层）正常站立
- 管理员指令（`/admin <密码>` 升级，默认密码 `123456`，**开服后务必修改**）

## 构建

```bash
# 双端插件
cd sync && mvn -q package
# 产物：java-plugin/target/BridgeSync-Java.jar、nukkit-plugin/target/BridgeSync-Nukkit.jar
```

映射表再生成、协议数据提取和 E2E 测试脚本见 `tools/`，设计文档见 `docs/README.md`。

## 适用场景

给老版本基岩客户端（0.14.3，如老设备、怀旧服）和现代 Java 客户端搭互通服。
协议细节都是逆向对齐的，版本升级需要重新核对包 ID 与方块表。

## License

[MIT](LICENSE)
