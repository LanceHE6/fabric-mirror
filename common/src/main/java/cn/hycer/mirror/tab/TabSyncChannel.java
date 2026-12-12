package cn.hycer.mirror.tab;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 跨服 Tab IPC 通信服务。
 * 主服监听本地端口（默认 mirror_port + 1000），镜像服作为客户端连接；建连/重连自动触发初始同步。
 */
public class TabSyncChannel {

    private static final Logger LOGGER = LoggerFactory.getLogger("mirror-tab");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final boolean isServer;
    private final int port;
    private final Consumer<TabSyncMessage> messageHandler;
    private final Runnable onConnected;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread loopThread;
    private volatile ServerSocket serverSocket;
    private final CopyOnWriteArrayList<SocketHandler> activeClients = new CopyOnWriteArrayList<>();
    private volatile Socket clientSocket;
    private BufferedWriter clientWriter;

    public TabSyncChannel(boolean isServer, int port, Consumer<TabSyncMessage> messageHandler, Runnable onConnected) {
        this.isServer = isServer;
        this.port = port;
        this.messageHandler = messageHandler;
        this.onConnected = onConnected;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) return;

        Thread t = isServer
                ? new Thread(this::runServerLoop, "Mirror-Tab-Channel-Server")
                : new Thread(this::runClientLoop, "Mirror-Tab-Channel-Client");
        t.setDaemon(true);
        this.loopThread = t;
        t.start();
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) return;

        Thread t = this.loopThread;
        if (t != null) {
            t.interrupt();
        }

        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {}

        for (var c : activeClients) {
            c.close();
        }
        activeClients.clear();

        synchronized (this) {
            clientWriter = null;
        }
        try {
            if (clientSocket != null) clientSocket.close();
        } catch (Exception ignored) {}
    }

    public boolean hasConnection() {
        if (!running.get()) return false;
        if (isServer) {
            return !activeClients.isEmpty();
        }
        synchronized (this) {
            return clientWriter != null;
        }
    }

    public void broadcast(TabSyncMessage msg) {
        if (!running.get()) return;
        try {
            String json = MAPPER.writeValueAsString(msg) + "\n";
            if (isServer) {
                for (var client : activeClients) {
                    client.send(json);
                }
            } else {
                synchronized (this) {
                    if (clientWriter != null) {
                        clientWriter.write(json);
                        clientWriter.flush();
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.debug("[TabSyncChannel] Send error: {}", e.getMessage());
        }
    }

    private void notifyConnected() {
        if (onConnected != null) {
            try {
                onConnected.run();
            } catch (Exception e) {
                LOGGER.warn("[TabSyncChannel] onConnected callback error", e);
            }
        }
    }

    private void runServerLoop() {
        while (running.get()) {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress("127.0.0.1", port));
                LOGGER.info("[TabSyncChannel] Server listening on 127.0.0.1:{}", port);

                while (running.get() && !serverSocket.isClosed()) {
                    Socket sock = serverSocket.accept();
                    SocketHandler handler = new SocketHandler(sock);
                    activeClients.add(handler);
                    Thread worker = new Thread(handler, "Mirror-Tab-Server-Worker");
                    worker.setDaemon(true);
                    worker.start();
                }
            } catch (Exception e) {
                if (running.get()) {
                    LOGGER.warn("[TabSyncChannel] Server socket error: {}, retrying in 3s...", e.getMessage());
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                try {
                    if (serverSocket != null) serverSocket.close();
                } catch (Exception ignored) {}
            }
        }
    }

    private void runClientLoop() {
        while (running.get()) {
            boolean wasConnected = false;
            try {
                Socket sock = new Socket();
                sock.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                clientSocket = sock;
                wasConnected = true;
                LOGGER.info("[TabSyncChannel] Connected to main server on 127.0.0.1:{}", port);

                BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                synchronized (this) {
                    clientWriter = new BufferedWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));
                }

                // 建连后立刻向主服推送本服在线玩家
                notifyConnected();

                String line;
                while (running.get() && (line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) {
                        try {
                            TabSyncMessage msg = MAPPER.readValue(line, TabSyncMessage.class);
                            messageHandler.accept(msg);
                        } catch (Exception e) {
                            LOGGER.warn("[TabSyncChannel] Parse message failed: {}", line, e);
                        }
                    }
                }
            } catch (Exception ignored) {
                // 连接断开或主服尚未就绪
            } finally {
                synchronized (this) {
                    clientWriter = null;
                }
                try {
                    if (clientSocket != null) clientSocket.close();
                } catch (Exception ignored) {}

                if (wasConnected) {
                    LOGGER.info("[TabSyncChannel] Disconnected from main server, clearing remote tab");
                    messageHandler.accept(new TabSyncMessage("OFFLINE", null));
                }

                if (running.get()) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }

    private class SocketHandler implements Runnable {
        private final Socket socket;
        private BufferedWriter writer;

        SocketHandler(Socket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                synchronized (this) {
                    writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                }

                LOGGER.info("[TabSyncChannel] Mirror client connected from {}", socket.getRemoteSocketAddress());
                // 新镜像服连入后立刻向对端推送主服当前在线列表
                notifyConnected();

                String line;
                while (running.get() && (line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) {
                        try {
                            TabSyncMessage msg = MAPPER.readValue(line, TabSyncMessage.class);
                            messageHandler.accept(msg);
                        } catch (Exception e) {
                            LOGGER.warn("[TabSyncChannel] Server parse error: {}", line, e);
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                close();
                activeClients.remove(this);
                if (activeClients.isEmpty()) {
                    LOGGER.info("[TabSyncChannel] Mirror client disconnected, clearing remote tab");
                    messageHandler.accept(new TabSyncMessage("OFFLINE", null));
                }
            }
        }

        public synchronized void send(String json) {
            if (writer != null) {
                try {
                    writer.write(json);
                    writer.flush();
                } catch (Exception e) {
                    close();
                }
            }
        }

        public void close() {
            try {
                socket.close();
            } catch (Exception ignored) {}
        }
    }
}
