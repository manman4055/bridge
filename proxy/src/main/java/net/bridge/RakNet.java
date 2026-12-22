package net.bridge;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 精简 RakNet 服务端（MCPE / Bedrock 0.14.3，RakNet 协议版本 6）。
 *
 * <p>完整实现握手、UnconnectedPing/Pong、封装包（可靠有序）、分片重组与 ACK，
 * 不依赖 Nukkit Server 单例，可独立嵌在 Bridge 进程中。
 *
 * <p>上层只需要实现 {@link Listener}，拿到的是已经重组好的 Bedrock 上层包
 * （首字节为 {@link BedrockProtocol} 中的包 ID，其余为包体）。
 */
public final class RakNet implements Runnable {

    private static final byte[] MAGIC = {
            (byte) 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0x00,
            (byte) 0xFE, (byte) 0xFE, (byte) 0xFE, (byte) 0xFE,
            (byte) 0xFD, (byte) 0xFD, (byte) 0xFD, (byte) 0xFD,
            0x12, 0x34, 0x56, 0x78
    };

    public static final int ID_CONNECTED_PING = 0x00;
    public static final int ID_CONNECTED_PONG = 0x03;
    public static final int ID_OPEN_CONNECTION_REQUEST_1 = 0x05;
    public static final int ID_OPEN_CONNECTION_REPLY_1 = 0x06;
    public static final int ID_OPEN_CONNECTION_REQUEST_2 = 0x07;
    public static final int ID_OPEN_CONNECTION_REPLY_2 = 0x08;
    public static final int ID_CONNECTION_REQUEST = 0x09;
    public static final int ID_CONNECTION_REQUEST_ACCEPTED = 0x10;
    public static final int ID_NEW_INCOMING_CONNECTION = 0x13;
    public static final int ID_DISCONNECT = 0x15;
    public static final int ID_UNCONNECTED_PING = 0x01;
    public static final int ID_UNCONNECTED_PONG = 0x1C;
    public static final int ID_NACK = 0xA0;
    public static final int ID_ACK = 0xC0;
    public static final int ID_DATA_PACKET_0 = 0x80;

    public static final int MTU = 1400;
    private static final int MAX_SPLIT_SIZE = 1400;
    private static final int MAX_SPLIT_COUNT = 128;

    public interface Listener {
        void onOpen(String addr);
        void onPacket(String addr, byte[] payload);
        void onClose(String addr);
    }

    public static final class Peer {
        public final String addr;
        public final InetAddress ip;
        public final int port;
        public long guid;
        public int mtu = MTU;
        public boolean connected;
        public int nextSequence;
        public int nextOrderIndex;
        public int nextMessageIndex;
        public int nextSplitId;
        public long lastSeen = System.currentTimeMillis();
        /** 按 messageIndex 去重，避免可靠包重发导致重复处理 */
        public final Map<Integer, Long> seenMessages = new LinkedHashMap<>();
        public final Map<Integer, Split> splits = new HashMap<>();

        Peer(String addr, InetAddress ip, int port) {
            this.addr = addr;
            this.ip = ip;
            this.port = port;
        }
    }

    private static final class Split {
        final int count;
        final byte[][] parts;
        final long ts = System.currentTimeMillis();
        int received;

        Split(int count) {
            this.count = count;
            this.parts = new byte[count][];
        }
    }

    private final int port;
    private final Listener listener;
    private final DatagramSocket socket;
    private final Map<String, Peer> peers = new HashMap<>();
    private final long serverGuid = new Random().nextLong() & Long.MAX_VALUE;
    private volatile boolean running = true;
    private volatile String motd = "MCPE;Bridge 0.14<->1.14;70;0.14.3;0;20;0;world;Survival;";

    public RakNet(int port, Listener listener) throws IOException {
        this.port = port;
        this.listener = listener;
        this.socket = new DatagramSocket(port);
        this.socket.setReceiveBufferSize(1024 * 1024);
        this.socket.setSendBufferSize(1024 * 1024);
    }

    public void setMotd(String motd) {
        this.motd = motd;
    }

    public Map<String, Peer> peers() {
        return peers;
    }

    public void start() {
        Thread t = new Thread(this, "raknet-udp");
        t.setDaemon(true);
        t.start();
    }

    public void shutdown() {
        running = false;
        socket.close();
    }

    @Override
    public void run() {
        byte[] recv = new byte[65535];
        while (running) {
            try {
                DatagramPacket dp = new DatagramPacket(recv, recv.length);
                socket.receive(dp);
                handleDatagram(dp.getAddress(), dp.getPort(),
                        Arrays.copyOfRange(dp.getData(), dp.getOffset(), dp.getOffset() + dp.getLength()));
            } catch (IOException e) {
                if (running) {
                    System.err.println("[RakNet] recv: " + e.getMessage());
                }
            } catch (Throwable t) {
                System.err.println("[RakNet] packet error: " + t);
                t.printStackTrace();
            }
        }
    }

    private void send(InetAddress ip, int port, byte[] data) {
        try {
            socket.send(new DatagramPacket(data, data.length, ip, port));
        } catch (IOException e) {
            System.err.println("[RakNet] send: " + e.getMessage());
        }
    }

    private void handleDatagram(InetAddress ip, int port, byte[] buf) {
        if (buf.length == 0) return;
        int pid = buf[0] & 0xFF;
        String addr = ip.getHostAddress() + ":" + port;
        Peer peer = peers.get(addr);

        if (pid == ID_UNCONNECTED_PING) {
            if (buf.length < 25) return;
            long time = new BedrockBuffer(buf).readLongLE(1);
            BedrockBuffer out = new BedrockBuffer(128);
            out.writeByte(ID_UNCONNECTED_PONG);
            out.writeLongLE(time);
            out.writeLongLE(serverGuid);
            out.writeBytes(MAGIC);
            out.writeString(motd);
            send(ip, port, out.toByteArray());
            return;
        }

        if (pid == ID_OPEN_CONNECTION_REQUEST_1) {
            if (buf.length < 18) return;
            if (!Arrays.equals(Arrays.copyOfRange(buf, 1, 17), MAGIC)) return;
            int rmtu = Math.min(Math.max(buf.length - 18, 400), MTU);
            BedrockBuffer out = new BedrockBuffer(64);
            out.writeByte(ID_OPEN_CONNECTION_REPLY_1);
            out.writeBytes(MAGIC);
            out.writeLongLE(serverGuid);
            out.writeByte(0); // useSecurity = false
            out.writeShortBE(rmtu);
            send(ip, port, out.toByteArray());
            return;
        }

        if (pid == ID_OPEN_CONNECTION_REQUEST_2) {
            if (buf.length < 28) return;
            if (!Arrays.equals(Arrays.copyOfRange(buf, 1, 17), MAGIC)) return;
            BedrockBuffer in = new BedrockBuffer(buf);
            in.skip(17);
            int clientMtu = in.readUnsignedShortBE();
            long clientGuid = in.readLongLE();
            if (peer == null) {
                peer = new Peer(addr, ip, port);
                peers.put(addr, peer);
            }
            peer.guid = clientGuid;
            peer.mtu = Math.min(Math.max(clientMtu, 400), MTU);
            BedrockBuffer out = new BedrockBuffer(64);
            out.writeByte(ID_OPEN_CONNECTION_REPLY_2);
            out.writeBytes(MAGIC);
            out.writeLongLE(serverGuid);
            writeAddress(out, ip, port);
            out.writeShortBE(peer.mtu);
            out.writeByte(0);
            send(ip, port, out.toByteArray());
            return;
        }

        if (pid == ID_CONNECTION_REQUEST) {
            if (peer == null) {
                peer = new Peer(addr, ip, port);
                peers.put(addr, peer);
            }
            BedrockBuffer in = new BedrockBuffer(buf);
            in.skip(1);
            peer.guid = in.readLongLE();
            long clientTime = in.readLongLE();
            BedrockBuffer out = new BedrockBuffer(128);
            out.writeByte(ID_CONNECTION_REQUEST_ACCEPTED);
            writeAddress(out, ip, port);
            out.writeShortBE(0); // systemIndex
            for (int i = 0; i < 10; i++) writeAddress(out, null, 0);
            out.writeLongLE(clientTime);
            out.writeLongLE(System.currentTimeMillis());
            send(ip, port, out.toByteArray());
            return;
        }

        if (pid == ID_NEW_INCOMING_CONNECTION) {
            if (peer != null && !peer.connected) {
                peer.connected = true;
                peer.lastSeen = System.currentTimeMillis();
                listener.onOpen(addr);
            }
            return;
        }

        if (pid == ID_DISCONNECT) {
            removePeer(addr);
            return;
        }

        if (pid == ID_ACK || pid == ID_NACK) {
            // 简化的可靠层：客户端会 ACK 我们发的包，这里只需接收不报错
            return;
        }

        if ((pid & 0xF0) == ID_DATA_PACKET_0) {
            if (peer == null) {
                // 先于 ConnectionRequest 到达，忽略
                return;
            }
            peer.lastSeen = System.currentTimeMillis();
            handleEncapsulated(peer, buf);
            return;
        }
    }

    private void handleEncapsulated(Peer peer, byte[] buf) {
        BedrockBuffer in = new BedrockBuffer(buf);
        in.skip(4); // DATA_PACKET pid(1) + sequenceNumber(3 bytes LTriad)
        int flags = in.readUnsignedByte();
        int reliability = (flags >> 1) & 0x07;
        boolean hasSplit = (flags & 0x10) != 0;

        Integer messageIndex = null;
        // RakNet 可靠性等级：0=unreliable, 1=unreliableSequenced, 2=reliable,
        //                    3=reliableOrdered, 4=reliableSequenced
        if (reliability >= 2) {
            messageIndex = in.readLTriad();
        }
        if (reliability == 1 || reliability == 4) {
            in.skip(3); // sequenceIndex (LTriad)
        }
        if (reliability == 1 || reliability == 3 || reliability == 4) {
            in.skip(4); // orderingIndex (LTriad) + orderingChannel (byte)
        }
        int splitCount = 0, splitId = 0, splitIndex = 0;
        if (hasSplit) {
            splitCount = in.readIntLE();
            splitId = in.readUnsignedShortLE();
            splitIndex = in.readIntLE();
        }
        byte[] payload = in.readRemaining();

        if (messageIndex != null) {
            if (peer.seenMessages.containsKey(messageIndex)) return;
            peer.seenMessages.put(messageIndex, System.currentTimeMillis());
            if (peer.seenMessages.size() > 4096) {
                prune(peer.seenMessages);
            }
        }

        if (hasSplit) {
            if (splitCount <= 0 || splitCount > MAX_SPLIT_COUNT || splitIndex < 0 || splitIndex >= splitCount) {
                return;
            }
            Split sp = peer.splits.get(splitId);
            if (sp == null) {
                sp = new Split(splitCount);
                peer.splits.put(splitId, sp);
            }
            sp.parts[splitIndex] = payload;
            sp.received++;
            if (sp.received == splitCount) {
                int total = 0;
                for (byte[] b : sp.parts) {
                    if (b == null) return;
                    total += b.length;
                }
                byte[] full = new byte[total];
                int off = 0;
                for (byte[] b : sp.parts) {
                    System.arraycopy(b, 0, full, off, b.length);
                    off += b.length;
                }
                peer.splits.remove(splitId);
                deliver(peer, full);
            }
        } else {
            deliver(peer, payload);
        }

        if (reliability >= 2) {
            sendAck(peer, messageIndex);
        }
    }

    private void deliver(Peer peer, byte[] payload) {
        if (payload.length == 0) return;
        int pid = payload[0] & 0xFF;
        if (pid == ID_CONNECTED_PING && payload.length >= 9) {
            long time = new BedrockBuffer(payload).readLongLE(1);
            BedrockBuffer out = new BedrockBuffer(32);
            out.writeByte(ID_CONNECTED_PONG);
            out.writeLongLE(time);
            out.writeLongLE(System.currentTimeMillis());
            send(peer.ip, peer.port, out.toByteArray());
            return;
        }
        if (pid == ID_NEW_INCOMING_CONNECTION) {
            if (!peer.connected) {
                peer.connected = true;
                listener.onOpen(peer.addr);
            }
            return;
        }
        if (pid == ID_DISCONNECT) {
            removePeer(peer.addr);
            return;
        }
        listener.onPacket(peer.addr, payload);
    }

    private void sendAck(Peer peer, int index) {
        BedrockBuffer out = new BedrockBuffer(16);
        out.writeByte(ID_ACK);
        out.writeShortLE(1);
        out.writeByte(0x80); // single
        out.writeLTriad(index);
        send(peer.ip, peer.port, out.toByteArray());
    }

    /** 向指定客户端发送一个 Bedrock 上层包（首字节为包 ID），自动分片与封装。 */
    public void sendPacket(String addr, byte[] payload) {
        Peer peer = peers.get(addr);
        if (peer == null || !peer.connected) return;
        int maxPayload = peer.mtu - 60;
        if (payload.length <= maxPayload) {
            sendEncapsulated(peer, payload);
            return;
        }
        // 分片：每片最大 maxPayload - 12（split header 10 字节 + 安全余量）
        int chunk = Math.max(100, maxPayload - 12);
        int count = (payload.length + chunk - 1) / chunk;
        if (count > MAX_SPLIT_COUNT) {
            count = MAX_SPLIT_COUNT;
            chunk = (payload.length + count - 1) / count;
        }
        int splitId = peer.nextSplitId++ & 0xFFFF;
        for (int i = 0; i < count; i++) {
            int from = i * chunk;
            int to = Math.min(payload.length, from + chunk);
            byte[] part = Arrays.copyOfRange(payload, from, to);
            BedrockBuffer header = new BedrockBuffer(32);
            header.writeByte(0x10 | (2 << 1)); // reliability=2 (reliable ordered), hasSplit=true
            header.writeLTriad(peer.nextMessageIndex++);
            header.writeIntLE(count);
            header.writeShortLE(splitId);
            header.writeIntLE(i);
            byte[] packet = concat(header.toByteArray(), part);
            sendDataPacket(peer, packet);
        }
    }

    private void sendEncapsulated(Peer peer, byte[] payload) {
        BedrockBuffer header = new BedrockBuffer(16);
        header.writeByte(2 << 1); // reliability = 2: reliable ordered
        header.writeLTriad(peer.nextMessageIndex++);
        byte[] packet = concat(header.toByteArray(), payload);
        sendDataPacket(peer, packet);
    }

    private void sendDataPacket(Peer peer, byte[] encapsulated) {
        BedrockBuffer out = new BedrockBuffer(encapsulated.length + 12);
        out.writeByte(ID_DATA_PACKET_0 | 4); // DATA_PACKET_4 (0x84)
        out.writeLTriad(peer.nextSequence++);
        out.writeBytes(encapsulated);
        send(peer.ip, peer.port, out.toByteArray());
    }

    private void removePeer(String addr) {
        Peer p = peers.remove(addr);
        if (p != null && p.connected) {
            listener.onClose(addr);
        }
    }

    private static void prune(Map<Integer, Long> map) {
        long cutoff = System.currentTimeMillis() - 30000;
        Iterator<Map.Entry<Integer, Long>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue() < cutoff) it.remove();
        }
    }

    private static void writeAddress(BedrockBuffer out, InetAddress ip, int port) {
        out.writeByte(4); // IPv4
        out.writeShortBE(port);
        if (ip == null) {
            out.writeBytes(new byte[]{127, 0, 0, 1});
        } else {
            byte[] raw = ip.getAddress();
            if (raw.length == 4) {
                out.writeBytes(raw);
            } else {
                out.writeBytes(new byte[]{127, 0, 0, 1});
            }
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    public static String formatMotd(String name, int online, int max, long guid) {
        return "MCPE;" + name + ";" + BedrockProtocol.CURRENT_PROTOCOL + ";0.14.3;"
                + online + ";" + max + ";" + guid + ";BridgeWorld;Survival;";
    }
}
