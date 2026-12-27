package net.bridge.sync;

import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 服务端 ↔ 服务端 TCP 长连接（UTF-8 JSON 行协议，自动重连 + 心跳）。
 * 链路只传输状态与事件，不模拟任何客户端。
 */
public final class SyncLink {

    public interface Listener {
        default void onConnect() {}
        void onMessage(JsonObject msg);
        default void onDisconnect() {}
    }

    private final String mode;          // "server" | "client"
    private final String host;
    private final int port;
    private final String side;
    private final Listener listener;

    private volatile Socket socket;
    private volatile BufferedWriter writer;
    private volatile boolean running = true;
    private volatile boolean connected = false;
    private final Thread worker;

    public SyncLink(String mode, String host, int port, String side, Listener listener) {
        this(mode, host, port, side, listener, null);
    }

    /** onConnect 在链路每次接通时回调（网络线程），可用于发送握手附加消息 */
    public SyncLink(String mode, String host, int port, String side, Listener listener, Runnable onConnect) {
        this.mode = mode;
        this.host = host;
        this.port = port;
        this.side = side;
        this.listener = listener;
        this.onConnect = onConnect;
        this.worker = new Thread(this::loop, "bridgesync-link-" + side);
        this.worker.setDaemon(true);
    }

    private final Runnable onConnect;

    public void start() {
        worker.start();
    }

    public void stop() {
        running = false;
        closeSocket();
    }

    public boolean isConnected() { return connected; }

    public synchronized boolean send(JsonObject msg) {
        BufferedWriter w = writer;
        if (w == null || socket == null || socket.isClosed()) return false;
        try {
            w.write(msg.toString());
            w.write('\n');
            w.flush();
            return true;
        } catch (IOException e) {
            closeSocket();
            return false;
        }
    }

    private void loop() {
        while (running) {
            Socket s = null;
            try {
                if ("server".equalsIgnoreCase(mode)) {
                    try (ServerSocket ss = new ServerSocket()) {
                        ss.setReuseAddress(true);
                        ss.bind(new InetSocketAddress(port));
                        log("[BridgeSync] " + side + " 等待对端服务端连接 :" + port);
                        s = ss.accept();
                    }
                } else {
                    s = new Socket();
                    s.connect(new InetSocketAddress(host, port), 3000);
                }
                s.setTcpNoDelay(true);
                s.setSoTimeout(0);
                socket = s;
                writer = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
                connected = true;
                send(SyncMessage.hello(side));
                log("[BridgeSync] " + side + " 对端服务端已连接: " + s.getRemoteSocketAddress());
                if (onConnect != null) {
                    try { onConnect.run(); } catch (Throwable t) { log("[BridgeSync] onConnect 回调异常: " + t); }
                }
                listener.onConnect();

                try (BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while (running && (line = r.readLine()) != null) {
                        if (line.isEmpty()) continue;
                        JsonObject msg = SyncMessage.parse(line);
                        if (msg == null) continue;
                        String t = SyncMessage.t(msg);
                        if ("PING".equals(t)) {
                            send(SyncMessage.pong());
                            continue;
                        }
                        if ("PONG".equals(t)) continue;
                        listener.onMessage(msg);
                    }
                }
            } catch (IOException e) {
                if (running) log("[BridgeSync] " + side + " 链路断开: " + e.getMessage());
            } catch (Throwable t) {
                log("[BridgeSync] " + side + " 链路异常: " + t);
            } finally {
                connected = false;
                closeSocket();
                try { listener.onDisconnect(); } catch (Throwable ignored) {}
            }
            if (!running) break;
            try { Thread.sleep(2000); } catch (InterruptedException ignored) { break; }
        }
    }

    private void closeSocket() {
        BufferedWriter w = writer;
        writer = null;
        if (w != null) try { w.close(); } catch (IOException ignored) {}
        Socket s = socket;
        socket = null;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }

    private static void log(String s) {
        System.out.println(s);
    }
}
