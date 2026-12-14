package org.ontograph.bolt;

import java.io.*;
import java.net.Socket;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 检查正式官方入口在原始网络字节上的握手、分块及超限行为。
 */
class BoltProtocolBoundaryTest {
    @Test
    void handshake_supportedVersionNegotiatesAndUnsupportedVersionCloses() throws Exception {
        withServer(new BoltProperties(), server -> {
            try (var socket = socket(server)) {
                assertEquals(5, handshake(socket, 0x404, 5, 0, 0));
            }
            try (var socket = socket(server)) {
                assertEquals(0, handshake(socket, 0x404, 3, 0, 0));
                assertEquals(-1, socket.getInputStream().read());
            }
        });
    }

    @Test
    void receive_fragmentedChunksAndNoop_preservesCompleteMessage() throws Exception {
        withServer(new BoltProperties(), server -> {
            try (var socket = socket(server)) {
                assertEquals(5, handshake(socket, 5, 0, 0, 0));
                var output = new DataOutputStream(socket.getOutputStream());
                output.writeShort(0);
                byte[] hello = PackStream.encode(1, List.of(Map.of("user_agent", "boundary-test")));
                for (byte value : hello) {
                    output.writeShort(1);
                    output.writeByte(value);
                }
                output.writeShort(0);
                output.flush();
                assertEquals(0x70, receive(socket).signature());
            }
        });
    }

    @Test
    void receive_oversizedChunkedMessage_rejectsBeforeReadingNextBody() throws Exception {
        withServer(new BoltProperties(), server -> {
            try (var socket = socket(server)) {
                authenticate(socket);
                var output = new DataOutputStream(socket.getOutputStream());
                byte[] chunk = new byte[65535];
                for (int i = 0; i < 16; i++) {
                    output.writeShort(chunk.length);
                    output.write(chunk);
                }
                output.writeShort(17);
                output.flush();
                assertEquals(0x7F, receive(socket).signature());
                assertEquals(-1, socket.getInputStream().read());
            }
        });
    }

    @Test
    void receive_partialMessage_hasTotalDeadlineAfterAuthentication() throws Exception {
        var properties = new BoltProperties();
        properties.setMessageTimeoutMs(150);
        withServer(properties, server -> {
            try (var socket = socket(server)) {
                authenticate(socket);
                var output = new DataOutputStream(socket.getOutputStream());
                output.writeShort(100);
                output.writeByte(0xB3);
                output.flush();
                assertEquals(-1, socket.getInputStream().read());
            }
        });
    }

    @Test
    void authentication_incompleteHello_hasTotalDeadline() throws Exception {
        var properties = new BoltProperties();
        properties.setAuthTimeoutMs(150);
        withServer(properties, server -> {
            try (var socket = socket(server)) {
                handshake(socket, 5, 0, 0, 0);
                assertEquals(-1, socket.getInputStream().read());
            }
        });
    }

    @Test
    void receive_excessiveStructureDepth_closesWithoutCallingQuery() throws Exception {
        withServer(new BoltProperties(), server -> {
            try (var socket = socket(server)) {
                authenticate(socket);
                var output = new DataOutputStream(socket.getOutputStream());
                var payload = new ByteArrayOutputStream();
                payload.writeBytes(new byte[]{(byte) 0xB3, 0x10, (byte) 0x81, 'x', (byte) 0xA1, (byte) 0x81, 'p'});
                for (int i = 0; i < 40; i++) payload.write(0x91);
                payload.write(1);
                payload.write(0xA0);
                byte[] bytes = payload.toByteArray();
                output.writeShort(bytes.length);
                output.write(bytes);
                output.writeShort(0);
                output.flush();
                assertEquals(-1, socket.getInputStream().read());
            }
        });
    }

    private static void authenticate(Socket socket) throws Exception {
        assertEquals(5, handshake(socket, 5, 0, 0, 0));
        byte[] bytes = PackStream.encode(1, List.of(Map.of("user_agent", "boundary-test")));
        var out = new DataOutputStream(socket.getOutputStream());
        out.writeShort(bytes.length);
        out.write(bytes);
        out.writeShort(0);
        out.flush();
        assertEquals(0x70, receive(socket).signature());
    }

    private static int handshake(Socket socket, int... versions) throws IOException {
        var output = new DataOutputStream(socket.getOutputStream());
        output.writeInt(0x6060B017);
        for (int version : versions) output.writeInt(version);
        output.flush();
        return new DataInputStream(socket.getInputStream()).readInt();
    }

    private static Socket socket(BoltServer server) throws IOException {
        var socket = new Socket("127.0.0.1", server.port());
        socket.setSoTimeout(3000);
        return socket;
    }

    private static PackStream.Structure receive(Socket socket) throws IOException {
        var input = new DataInputStream(socket.getInputStream());
        var bytes = new ByteArrayOutputStream();
        int length;
        while ((length = input.readUnsignedShort()) != 0) bytes.write(input.readNBytes(length));
        return PackStream.decode(bytes.toByteArray());
    }

    private static void withServer(BoltProperties properties, Scenario scenario) throws Exception {
        properties.setPort(0);
        var service = mock(GraphService.class);
        var server = new BoltServer(service, properties);
        server.start();
        try {
            scenario.run(server);
            verifyNoInteractions(service);
        } finally {
            server.stop();
        }
    }

    private interface Scenario {
        void run(BoltServer server) throws Exception;
    }
}
