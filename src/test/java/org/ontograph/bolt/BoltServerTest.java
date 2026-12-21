package org.ontograph.bolt;

import java.io.*;
import java.net.Socket;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.AuthenticationException;
import org.neo4j.driver.exceptions.ClientException;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BoltServerTest {
    @Test
    void query_workerCapacityRejectsBeforeBusinessRunAndReleasesTheExistingQuery() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(service.query(eq(schema), eq("blocked"), anyMap(), any(QueryCancellation.class), anyString())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS), "未释放受控查询");
            return new GraphService.Result(1, List.of("n"), List.of(List.of(1L)), false);
        });
        var properties = options();
        properties.setWorkerThreads(1);
        var registry = new SimpleMeterRegistry();
        var server = new BoltServer(service, properties, new BoltMetrics(registry));
        server.start();
        try (var first = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(), AuthTokens.none());
             var second = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(), AuthTokens.none());
             var workers = Executors.newSingleThreadExecutor()) {
            // 先建立两条独立驱动连接，使拒绝明确发生在RUN调度而不是首次握手。
            first.verifyConnectivity();
            second.verifyConnectivity();
            var query = workers.submit(() -> {
                try (var session = first.session(SessionConfig.forDatabase("modern"))) {
                    return session.run("blocked").single().get("n").asLong();
                }
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                try (var session = second.session(SessionConfig.forDatabase("modern"))) {
                    var failure = assertThrows(org.neo4j.driver.exceptions.TransientException.class,
                            () -> session.run("rejected").consume());
                    assertEquals("Neo.TransientError.Request.NoThreadsAvailable", failure.code());
                }
                verify(service, never()).query(eq(schema), eq("rejected"), anyMap(), any(QueryCancellation.class), anyString());
            } finally {
                release.countDown();
            }
            assertEquals(1L, query.get(5, TimeUnit.SECONDS));
            verify(service, times(1)).query(eq(schema), eq("blocked"), anyMap(), any(QueryCancellation.class), anyString());
        } finally {
            release.countDown();
            server.stop();
            assertEquals(0, registry.get("ontograph.bolt.connections.active").gauge().value());
            assertEquals(0, registry.get("ontograph.bolt.results.reserved").gauge().value());
            registry.close();
        }
    }

    @Test
    void draining_newRunIsRejectedWhileAcceptedResultCanStillBeConsumed() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        when(service.query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString()))
                .thenReturn(new GraphService.Result(1, List.of("n"), List.of(List.of(1L), List.of(2L)), false));
        var properties = new org.ontograph.cluster.ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8);
        var admission = new org.ontograph.cluster.WorkAdmission(properties);
        var server = new BoltServer(service, options(), BoltMetrics.NONE, admission);
        server.start();
        try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(), AuthTokens.none(), Config.builder().withFetchSize(1).build());
             var first = driver.session(SessionConfig.forDatabase("modern")); var second = driver.session(SessionConfig.forDatabase("modern"))) {
            var pending = first.run("query");
            admission.drain();
            assertThrows(org.neo4j.driver.exceptions.TransientException.class, () -> second.run("query").consume());
            assertEquals(2, pending.list().size());
            verify(service, times(1)).query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString());
        } finally {
            server.stop();
        }
    }

    @Test
    void metadata_unavailableIsTransientAndRecoveryDoesNotReexecuteFailedRun() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        var server = new BoltServer(service, options());
        server.start();
        try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(), AuthTokens.none());
             var session = driver.session(SessionConfig.forDatabase("modern"))) {
            for (var reason : List.of(MetadataFailure.Reason.STORE_BUSY, MetadataFailure.Reason.STORE_UNAVAILABLE)) {
                doThrow(new MetadataFailure(reason, "元数据暂不可用")).when(service).schema("modern");
                var error = assertThrows(org.neo4j.driver.exceptions.TransientException.class, () -> session.run("query").consume());
                assertEquals("Neo.TransientError.General.DatabaseUnavailable", error.code());
                verify(service, never()).query(any(GraphService.PublishedSchema.class), anyString(), anyMap(), any(QueryCancellation.class), anyString());
            }
            doReturn(Optional.of(schema)).when(service).schema("modern");
            when(service.query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString()))
                    .thenReturn(new GraphService.Result(1, List.of("n"), List.of(List.of(1L)), false));
            assertEquals(1, session.run("query").single().get("n").asLong());
            verify(service, times(1)).query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString());
        } finally {
            server.stop();
        }
    }

    @Test
    void protocol_legacy44_rejectsUnsupportedVersionBeforeQuery() throws Exception {
        var service = mock(GraphService.class);
        var server = new BoltServer(service, options());
        server.start();
        try (var socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(3000);
            var output = new DataOutputStream(socket.getOutputStream());
            output.writeInt(0x6060B017);
            output.writeInt(0x404);
            for (int i = 0; i < 3; i++) output.writeInt(0);
            output.flush();
            assertEquals(0, new DataInputStream(socket.getInputStream()).readInt());
            assertEquals(-1, socket.getInputStream().read());
            verifyNoInteractions(service);
        } finally {
            server.stop();
        }
    }

    private static void send(DataOutputStream out, int signature, Object... fields) throws IOException {
        byte[] bytes = PackStream.encode(signature, Arrays.asList(fields));
        out.writeShort(bytes.length);
        out.write(bytes);
        out.writeShort(0);
        out.flush();
    }

    private static PackStream.Structure receive(DataInputStream in) throws IOException {
        var bytes = new ByteArrayOutputStream();
        int size;
        while ((size = in.readUnsignedShort()) != 0) bytes.write(in.readNBytes(size));
        return PackStream.decode(bytes.toByteArray());
    }

    @Test
    void query_unencodableResult_failsBeforeRecordsAndSessionCanRecover() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        when(service.query(eq(schema), anyString(), anyMap(), any(org.ontograph.executor.QueryCancellation.class), anyString())).thenAnswer(invocation -> {
            Object second = invocation.<String>getArgument(1).equals("invalid") ? new Object()
                    : new java.math.BigDecimal("12345678901234567890.123456789");
            return new GraphService.Result(1, List.of("value"), List.of(List.of(1L), List.of(second)), false);
        });
        var registry = new SimpleMeterRegistry();
        var server = new BoltServer(service, options(), new BoltMetrics(registry));
        server.start();
        try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(), AuthTokens.none());
             var session = driver.session(SessionConfig.forDatabase("modern"))) {
            var failure = assertThrows(ClientException.class, () -> session.run("invalid"));
            assertEquals("Neo.ClientError.Statement.TypeError", failure.code());
            assertEquals(0, registry.get("ontograph.bolt.results.reserved").gauge().value());
            assertEquals(0, registry.get("ontograph.bolt.results.buffered").gauge().value());
            var rows = session.run("valid").list();
            assertEquals(2, rows.size());
            assertEquals("12345678901234567890.123456789", rows.get(1).get("value").asString());
        } finally {
            server.stop();
            assertEquals(0, registry.get("ontograph.bolt.connections.active").gauge().value());
            assertEquals(0, registry.get("ontograph.bolt.rows.buffered").gauge().value());
            registry.close();
        }
    }

    @Test
    void query_officialDriver_supportsAuthParametersDatabaseAndPartialPull() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(7, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        when(service.query(eq(schema), anyString(), anyMap(), any(org.ontograph.executor.QueryCancellation.class), anyString())).thenAnswer(invocation -> {
            Map<String, Object> parameters = invocation.getArgument(2);
            return new GraphService.Result(7, List.of("name", "index"),
                    List.of(List.of(parameters.get("name"), 1L), List.of("second", 2L), List.of("third", 3L)), false);
        });
        var options = options();
        options.setUsername("reader");
        options.setPassword("test-secret");
        var server = new BoltServer(service, options);
        server.start();
        try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(),
                AuthTokens.basic("reader", "test-secret"), Config.builder().withFetchSize(1).build())) {
            driver.verifyConnectivity();
            try (var session = driver.session(SessionConfig.forDatabase("modern"))) {
                var rows = session.run("MATCH (p:person {name:$name}) RETURN p.name", Map.of("name", "中文")).list();
                assertEquals(3, rows.size());
                assertEquals("中文", rows.get(0).get("name").asString());
                assertEquals(3L, rows.get(2).get("index").asLong());
            }
            verify(service).query(eq(schema), anyString(), eq(Map.of("name", "中文")), any(org.ontograph.executor.QueryCancellation.class), anyString());
        } finally {
            server.stop();
        }
    }

    @Test
    void query_failureAndUnconsumedResult_driverRecoversSession() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        when(service.query(eq(schema), anyString(), anyMap(), any(org.ontograph.executor.QueryCancellation.class), anyString())).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(1).equals("invalid"))
                throw new IllegalArgumentException("查询语法错误");
            return new GraphService.Result(1, List.of("n"), List.of(List.of(1L), List.of(2L)), false);
        });
        var server = new BoltServer(service, options());
        server.start();
        try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(), AuthTokens.none(),
                Config.builder().withFetchSize(1).build());
             var session = driver.session(SessionConfig.forDatabase("modern"))) {
            var failure = assertThrows(ClientException.class, () -> session.run("invalid").consume());
            assertEquals("Neo.ClientError.Statement.ArgumentError", failure.code());
            assertEquals(2, session.run("valid").list().size());
            session.run("valid").consume();
            assertEquals(2, session.run("valid").list().size());
            assertThrows(ClientException.class, session::beginTransaction);
        } finally {
            server.stop();
        }
    }

    @Test
    void hello_wrongPassword_refusesBeforeQuery() throws Exception {
        var service = mock(GraphService.class);
        var options = options();
        options.setUsername("reader");
        options.setPassword("right-password");
        var server = new BoltServer(service, options);
        server.start();
        try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(),
                AuthTokens.basic("reader", "wrong-password"))) {
            assertThrows(AuthenticationException.class, driver::verifyConnectivity);
            verifyNoInteractions(service);
        } finally {
            server.stop();
        }
    }

    @Test
    void protocol_unsupportedHandshakeAndMalformedMessage_closeConnection() throws Exception {
        var server = new BoltServer(mock(GraphService.class), options());
        server.start();
        try {
            try (var socket = new Socket("127.0.0.1", server.port())) {
                socket.setSoTimeout(2000);
                var out = new DataOutputStream(socket.getOutputStream());
                out.writeInt(0x6060B017);
                for (int i = 0; i < 4; i++) out.writeInt(3);
                assertEquals(0, new DataInputStream(socket.getInputStream()).readInt());
                assertEquals(-1, socket.getInputStream().read());
            }
            try (var socket = new Socket("127.0.0.1", server.port())) {
                socket.setSoTimeout(2000);
                var out = new DataOutputStream(socket.getOutputStream());
                out.writeInt(0x6060B017);
                out.writeInt(0x00030305);
                for (int i = 0; i < 3; i++) out.writeInt(0);
                assertEquals(5, new DataInputStream(socket.getInputStream()).readInt());
                out.writeShort(1);
                out.writeByte(0);
                out.writeShort(0);
                assertEquals(0x7F, receive(new DataInputStream(socket.getInputStream())).signature());
                assertEquals(-1, socket.getInputStream().read());
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void protocol_connectionLimitAndShutdown_releaseSockets() throws Exception {
        var options = options();
        options.setMaxConnections(1);
        var server = new BoltServer(mock(GraphService.class), options);
        server.start();
        try (var first = new Socket("127.0.0.1", server.port())) {
            first.setSoTimeout(2000);
            var out = new DataOutputStream(first.getOutputStream());
            out.writeInt(0x6060B017);
            out.writeInt(5);
            for (int i = 0; i < 3; i++) out.writeInt(0);
            assertEquals(5, new DataInputStream(first.getInputStream()).readInt());
            try (var second = new Socket("127.0.0.1", server.port())) {
                second.setSoTimeout(2000);
                assertEquals(-1, second.getInputStream().read());
            }
            server.stop();
            assertEquals(-1, first.getInputStream().read());
        } finally {
            server.stop();
        }
    }

    @Test
    void query_bufferedResultLimit_releasesAfterDiscardAndAllowsNextQuery() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        when(service.query(eq(schema), anyString(), anyMap(), any(org.ontograph.executor.QueryCancellation.class), anyString()))
                .thenReturn(new GraphService.Result(1, List.of("n"), List.of(List.of(1L), List.of(2L), List.of(3L)), false));
        var options = options();
        options.setMaxBufferedResults(1);
        var registry = new SimpleMeterRegistry();
        var server = new BoltServer(service, options, new BoltMetrics(registry));
        server.start();
        try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(), AuthTokens.none(), Config.builder().withFetchSize(1).build());
             var first = driver.session(SessionConfig.forDatabase("modern"));
             var second = driver.session(SessionConfig.forDatabase("modern"))) {
            var pending = first.run("query");
            assertEquals(1, registry.get("ontograph.bolt.results.reserved").gauge().value());
            assertEquals(1, registry.get("ontograph.bolt.results.buffered").gauge().value());
            assertTrue(registry.get("ontograph.bolt.rows.buffered").gauge().value() > 0);
            assertThrows(org.neo4j.driver.exceptions.TransientException.class, () -> second.run("query").consume());
            verify(service, times(1)).query(eq(schema), anyString(), anyMap(), any(org.ontograph.executor.QueryCancellation.class), anyString());
            assertEquals(1, registry.get("ontograph.bolt.results.rejected").counter().count());
            pending.consume();
            assertEquals(0, registry.get("ontograph.bolt.rows.buffered").gauge().value());
            assertEquals(0, registry.get("ontograph.bolt.results.reserved").gauge().value());
            assertEquals(3, second.run("query").list().size());
        } finally {
            server.stop();
            assertEquals(0, registry.get("ontograph.bolt.connections.active").gauge().value());
            assertEquals(0, registry.get("ontograph.bolt.results.reserved").gauge().value());
            registry.close();
        }
    }

    @Test
    void start_invalidConfigurationOrDisabledService_doesNotAccessDoris() throws Exception {
        var service = mock(GraphService.class);
        var options = options();
        options.setEnabled(false);
        var disabled = new BoltServer(service, options);
        disabled.start();
        assertEquals(-1, disabled.port());
        disabled.stop();
        options = options();
        options.setPassword("missing-user");
        assertThrows(IllegalArgumentException.class, new BoltServer(service, options)::start);
        options = options();
        options.setAddress("0.0.0.0");
        assertThrows(IllegalArgumentException.class, new BoltServer(service, options)::start);
        options = options();
        options.setWorkerThreads(0);
        assertThrows(IllegalArgumentException.class, new BoltServer(service, options)::start);
        verifyNoInteractions(service);
    }

    @Test
    void start_bindFailure_cleansUpAndCanStartAgain() throws Exception {
        var options = options();
        try (var occupied = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            options.setPort(occupied.getLocalPort());
            var server = new BoltServer(mock(GraphService.class), options);
            assertThrows(IOException.class, server::start);
            assertEquals(-1, server.port());
            options.setPort(0);
            try {
                server.start();
                assertTrue(server.port() > 0);
            } finally {
                server.stop();
                server.stop();
            }
        }
    }

    private static BoltProperties options() {
        var options = new BoltProperties();
        options.setPort(0);
        options.setDefaultGraph("modern");
        return options;
    }
}
