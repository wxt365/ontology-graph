package org.ontograph;

import java.io.IOException;
import java.net.*;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 仅用于本地测试的 TCP 故障代理；不修改宿主机网络规则，也不影响直连 Doris 的清理连接。
 */
final class FaultProxy implements AutoCloseable {
    enum Mode {PASS, BLACKHOLE, DISCONNECT}

    private final ServerSocket listener;
    private final InetSocketAddress target;
    private final ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong accepted = new AtomicLong();
    private volatile Mode mode = Mode.PASS;
    private volatile boolean closed;

    FaultProxy(String jdbcUrl) throws IOException {
        // 普通URI不能解析多FE authority；由实际JDBC驱动解析，代理只切断首个测试入口。
        var host = com.mysql.cj.conf.ConnectionUrl
                .getConnectionUrlInstance(jdbcUrl, new java.util.Properties()).getMainHost();
        target = new InetSocketAddress(host.getHost(), host.getPort());
        listener = new ServerSocket(0, 32, InetAddress.getLoopbackAddress());
        tasks.submit(this::accept);
    }

    String jdbcUrl(String original) {
        var uri = URI.create(original.substring("jdbc:".length()));
        return "jdbc:mysql://127.0.0.1:" + listener.getLocalPort() + uri.getRawPath()
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    void mode(Mode mode) {
        this.mode = mode;
        if (mode == Mode.DISCONNECT) sockets.forEach(FaultProxy::closeSocket);
    }

    long droppedBytes() {
        return dropped.get();
    }

    long acceptedConnections() {
        return accepted.get();
    }

    private void accept() {
        while (!closed) {
            try {
                var client = listener.accept();
                accepted.incrementAndGet();
                sockets.add(client);
                tasks.submit(() -> connect(client));
            } catch (IOException error) {
                if (!closed) throw new IllegalStateException("测试代理监听失败", error);
            }
        }
    }

    private void connect(Socket client) {
        var upstream = new Socket();
        sockets.add(upstream);
        try {
            if (closed || mode == Mode.DISCONNECT) {
                closePair(client, upstream);
                return;
            }
            upstream.connect(target, 1000);
            tasks.submit(() -> relay(client, upstream));
            relay(upstream, client);
        } catch (IOException error) {
            closePair(client, upstream);
        }
    }

    private void relay(Socket from, Socket to) {
        try {
            byte[] buffer = new byte[8192];
            var input = from.getInputStream();
            var output = to.getOutputStream();
            int length;
            while ((length = input.read(buffer)) != -1) {
                if (mode == Mode.BLACKHOLE) dropped.addAndGet(length);
                else if (mode == Mode.DISCONNECT || closed) break;
                else {
                    output.write(buffer, 0, length);
                    output.flush();
                }
            }
        } catch (IOException ignored) {
            // 故障注入或对端网络期限到达会关闭 socket，这是测试预期行为。
        } finally {
            closePair(from, to);
        }
    }

    private void closePair(Socket first, Socket second) {
        closeSocket(first);
        closeSocket(second);
        sockets.remove(first);
        sockets.remove(second);
    }

    private static void closeSocket(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() throws Exception {
        closed = true;
        listener.close();
        sockets.forEach(FaultProxy::closeSocket);
        tasks.shutdownNow();
        if (!tasks.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException("测试代理任务未退出");
    }
}
