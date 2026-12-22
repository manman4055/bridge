package net.bridge;

import java.io.IOException;

/**
 * 命令行入口：连上 Java 1.14 服务端，打印握手/登录/区块/实体等关键事件。
 *
 * 用法：java -cp target/bridge.jar net.bridge.Main [host] [port] [username]
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        // 用法：
        //   java -cp bridge.jar net.bridge.Main serve [javaHost] [javaPort] [bedrockPort]
        //   java -cp bridge.jar net.bridge.Main [javaHost] [javaPort] [username]   (Java 协议栈自测)
        if (args.length > 0 && args[0].equalsIgnoreCase("serve")) {
            String javaHost = args.length > 1 ? args[1] : "127.0.0.1";
            int javaPort = args.length > 2 ? Integer.parseInt(args[2]) : 25565;
            int bedrockPort = args.length > 3 ? Integer.parseInt(args[3]) : 19132;
            JavaPacketIds.verify();
            BridgeServer server = new BridgeServer(javaHost, javaPort, bedrockPort);
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));
            new java.util.concurrent.CountDownLatch(1).await();
        }
        String host = args.length > 0 ? args[0] : "127.0.0.1";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 25565;
        String user = args.length > 2 ? args[2] : "BridgeTest";

        JavaPacketIds.verify();
        JavaGameClient.debug = true;

        final int[] counts = new int[8];
        JavaGameClient client = null;
        try {
            client = new JavaGameClient(host, port, user, new JavaGameClient.Handler() {
                @Override
                public void onJoinGame(int entityId, int dimension, double x, double y, double z,
                                       String worldName, int difficulty) {
                    System.out.println("[JoinGame] entityId=" + entityId + " dimension=" + dimension
                            + " world=" + worldName + " difficulty=" + difficulty);
                }

                @Override
                public void onChunk(JavaGameClient.Chunk c) {
                    counts[0]++;
                    if (counts[0] <= 5) {
                        System.out.println("[Chunk] x=" + c.chunkX + " z=" + c.chunkZ
                                + " full=" + c.fullChunk + " bitmask=0x" + Integer.toHexString(c.bitmask)
                                + " dataLen=" + c.data.length
                                + " hm=" + (c.heightmaps != null ? c.heightmaps.compound().keySet() : "null")
                                + " blockEntities=" + c.blockEntityCount);
                    }
                }

                @Override
                public void onEntity(JavaGameClient.Entity e) {
                    counts[1]++;
                    System.out.println("[Entity] id=" + e.id + " player=" + e.player
                            + " pos=(" + e.x + ", " + e.y + ", " + e.z + ")");
                }

                @Override
                public void onEntityRemove(int entityId) {
                    counts[2]++;
                }

                @Override
                public void onEntityMove(int entityId, double dx, double dy, double dz,
                                         boolean onGround) {
                    counts[3]++;
                }

                @Override
                public void onPlayerInfo(JavaGameClient.PlayerEntry e, boolean remove) {
                    counts[4]++;
                    System.out.println("[PlayerInfo] " + e.name + " remove=" + remove);
                }

                @Override
                public void onPosition(double x, double y, double z, float yaw, float pitch,
                                       int teleportId) {
                    counts[5]++;
                    System.out.println("[Position] " + x + ", " + y + ", " + z
                            + " yaw=" + yaw + " pitch=" + pitch + " tp=" + teleportId);
                }

                @Override
                public void onTime(long worldAge, long timeOfDay) {
                    counts[6]++;
                }

                @Override
                public void onSpawnPosition(int x, int y, int z) {
                    System.out.println("[Spawn] " + x + ", " + y + ", " + z);
                }

                @Override
                public void onChat(String message) {
                    System.out.println("[Chat] " + message);
                }

                @Override
                public void onDisconnect(String reason) {
                    System.out.println("[断开] " + reason);
                }

                @Override
                public void onUnknown(int packetId, PacketBuffer buf) {
                    counts[7]++;
                    if (counts[7] <= 8) {
                        System.out.println("[未知包] id=0x" + Integer.toHexString(packetId)
                                + " 剩余=" + buf.readableBytes());
                    }
                }
            });

            System.out.println("正在连接 " + host + ":" + port + " ...");
            client.login();
            System.out.println("登录成功，进入 PLAY 状态");

            long deadline = System.currentTimeMillis() + 15000;
            while (System.currentTimeMillis() < deadline) {
                if (!client.tick()) {
                    break;
                }
            }
            System.out.println("统计: 区块=" + counts[0] + " 实体=" + counts[1]
                    + " 实体移除=" + counts[2] + " 实体移动=" + counts[3]
                    + " 玩家列表=" + counts[4] + " 位置=" + counts[5]
                    + " 时间=" + counts[6] + " 未知包=" + counts[7]);
        } catch (IOException e) {
            System.err.println("错误: " + e.getMessage());
            e.printStackTrace();
        } finally {
            if (client != null) {
                client.connection().close();
            }
        }
    }
}
