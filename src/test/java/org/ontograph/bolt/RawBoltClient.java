package org.ontograph.bolt;

import java.io.*;
import java.net.Socket;
import java.util.*;

/**
 * 仅用于构造执行中 RESET/断连场景，避开驱动等待 RUN 完成后才发送清理消息的行为。
 */
public final class RawBoltClient implements AutoCloseable {
    private final Socket socket;
    private final DataInputStream input;
    private final DataOutputStream output;
    private String lastFailureCode;

    public RawBoltClient(int port) throws IOException {
        this(port, 0);
    }

    /**
     * 小接收窗口用于慢读验收；必须在连接建立前设置，避免操作系统提前协商大窗口。
     */
    public RawBoltClient(int port, int receiveBufferBytes) throws IOException {
        socket = new Socket();
        try {
            if (receiveBufferBytes > 0) socket.setReceiveBufferSize(receiveBufferBytes);
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 5000);
            socket.setSoTimeout(5000);
            input = new DataInputStream(socket.getInputStream());
            output = new DataOutputStream(socket.getOutputStream());
            output.writeInt(0x6060B017);
            output.writeInt(5);
            for (int i = 0; i < 3; i++) output.writeInt(0);
            output.flush();
            if (input.readInt() != 5) throw new IOException("未协商到 Bolt 5.0");
            send(1, Map.of("user_agent", "ontograph-cancellation-test"));
            if (receive() != 0x70) throw new IOException("HELLO 未成功");
        } catch (IOException | RuntimeException error) {
            try {
                socket.close();
            } catch (IOException cleanup) {
                error.addSuppressed(cleanup);
            }
            throw error;
        }
    }

    public void run(String query) throws IOException {
        run("modern", query, Map.of());
    }

    public void run(String graph, String query, Map<String, Object> parameters) throws IOException {
        send(0x10, query, parameters, Map.of("db", graph));
    }

    public void reset() throws IOException {
        send(0x0F);
    }

    public void pull() throws IOException {
        send(0x3F, Map.of("n", -1L));
    }

    private void send(int signature, Object... fields) throws IOException {
        byte[] payload = PackStream.encode(signature, Arrays.asList(fields));
        output.writeShort(payload.length);
        output.write(payload);
        output.writeShort(0);
        output.flush();
    }

    public int receive() throws IOException {
        var bytes = new ByteArrayOutputStream();
        int length;
        while (true) {
            length = input.readUnsignedShort();
            if (length == 0) {
                if (bytes.size() > 0) break;
                continue;
            }
            bytes.write(input.readNBytes(length));
        }
        var response = PackStream.decode(bytes.toByteArray());
        lastFailureCode = response.signature() == 0x7F && response.fields().getFirst() instanceof Map<?, ?> failure
                ? String.valueOf(failure.get("code")) : null;
        return response.signature();
    }

    public String lastFailureCode() {
        return lastFailureCode;
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
