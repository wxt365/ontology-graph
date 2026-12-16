package org.ontograph;

import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.ClientException;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.planner.Compiler;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 正式官方 Bolt 入口的关闭与取消回归。服务基础设施使用真实装配，不启动 Neo4j 数据库。
 */
class OfficialBoltLifecycleTest {
    @Test
    @org.junit.jupiter.api.Timeout(60)
    void officialProtocol_stalledReader_hitsWriteDeadlineAndReleasesWorkerResultsAndConnection() throws Exception {
        var service = largeResultService();
        var properties = new org.ontograph.bolt.BoltProperties();
        properties.setPort(0);
        properties.setDefaultGraph("modern");
        properties.setWorkerThreads(2);
        properties.setMaxConnections(2);
        properties.setMaxBufferedResults(1);
        properties.setWriteTimeoutMs(30000);
        var deadlineReached = new java.util.concurrent.CountDownLatch(1);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                "org.neo4j.bolt.runtime.throttle.ChannelWriteThrottleHandler");
        var appender = new ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override
            protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
                if (event.getThrowableProxy() != null && event.getThrowableProxy().getClassName()
                        .equals("org.neo4j.bolt.transport.TransportThrottleException")) deadlineReached.countDown();
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            withEndpoint(service, properties, (port, official) -> {
                try (var slow = new org.ontograph.bolt.RawBoltClient(port, 1024);
                     var driver = GraphDatabase.driver("bolt://127.0.0.1:" + port, AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    slow.run("large");
                    assertEquals(0x70, slow.receive());
                    slow.pull(); // 此后停止读取，保留客户端 socket，不能用主动断连替代写阻塞。
                    // 结果交给网络缓冲与第二个 RUN 存在时序竞争：结果额度尚未释放时须快速拒绝，
                    // 已释放时可成功；两种情况都不能让健康连接无期限等待慢客户端。
                    try {
                        assertEquals(1L, session.run("scalar").single().get("value").asLong());
                    } catch (org.neo4j.driver.exceptions.TransientException error) {
                        assertEquals("Neo.TransientError.General.DatabaseUnavailable", error.code());
                    }
                    long started = System.nanoTime();
                    assertTrue(deadlineReached.await(40, java.util.concurrent.TimeUnit.SECONDS), "未观察到官方写阻塞期限触发");
                    assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= 25000,
                            "连接在写阻塞期限前意外退出");
                    long recoverBy = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (true) {
                        try {
                            assertEquals(1L, session.run("scalar").single().get("value").asLong());
                            break;
                        } catch (org.neo4j.driver.exceptions.TransientException error) {
                            if (System.nanoTime() >= recoverBy) throw error;
                            Thread.sleep(25);
                        }
                    }
                    // 已有驱动连接占用一个额度；新连接成功说明服务端已释放慢读连接的额度。
                    org.ontograph.bolt.RawBoltClient replacementClient;
                    long connectBy = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (true) {
                        try {
                            replacementClient = new org.ontograph.bolt.RawBoltClient(port);
                            break;
                        } catch (java.io.IOException error) {
                            if (System.nanoTime() >= connectBy) throw error;
                            Thread.sleep(25);
                        }
                    }
                    try (var replacement = replacementClient) {
                        replacement.run("scalar");
                        assertEquals(0x70, replacement.receive());
                    }
                }
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void officialProtocol_disconnectWithQueuedWrites_keepsOfficialErrorHandlingAndReleasesResults() throws Exception {
        var service = largeResultService();
        var properties = new org.ontograph.bolt.BoltProperties();
        properties.setPort(0);
        properties.setDefaultGraph("modern");
        properties.setMaxBufferedResults(1);
        withEndpoint(service, properties, (port, server) -> {
            // 同一服务连续断开20个正在发送大结果的客户端，每次都确认下一连接可用。
            for (int iteration = 0; iteration < 20; iteration++) {
                try (var client = new org.ontograph.bolt.RawBoltClient(port, 1024)) {
                    client.run("large");
                    assertEquals(0x70, client.receive());
                    client.pull();
                    assertEquals(0x71, client.receive()); // 确认发送已开始，留下后续记录后断开。
                }
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + port, AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (true) {
                        try {
                            assertEquals(1L, session.run("scalar").single().get("value").asLong());
                            break;
                        } catch (org.neo4j.driver.exceptions.TransientException error) {
                            if (System.nanoTime() >= deadline) throw error;
                            Thread.sleep(25);
                        }
                    }
                }
            }
        });
    }

    private static GraphService largeResultService() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")), "modern");
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        // 约 7.8 MiB，低于公共执行器的 8 MiB 结果预算；隔离验证网络发送，不冒充真实 Doris 负载。
        var large = new GraphService.Result(1, List.of("value"), Collections.nCopies(500, List.of("x".repeat(16384))), false);
        when(service.query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class))).thenAnswer(invocation ->
                invocation.<String>getArgument(1).equals("large") ? large
                        : new GraphService.Result(1, List.of("value"), List.of(List.of(1L)), false));
        return service;
    }

    @Test
    void officialProtocol_rejectDuringHandshakeDecode_releasesMemoryAfterDecoderUnwinds() throws Exception {
        withEndpoint(mock(GraphService.class), (port, server) -> {
            for (int i = 0; i < 20; i++) {
                try (var socket = new java.net.Socket("127.0.0.1", port)) {
                    socket.setSoTimeout(3000);
                    var output = new java.io.DataOutputStream(socket.getOutputStream());
                    output.writeInt(0x6060B017);
                    output.writeInt(0x404);
                    for (int j = 0; j < 3; j++) output.writeInt(0);
                    output.flush();
                    assertEquals(0, new java.io.DataInputStream(socket.getInputStream()).readInt());
                    assertEquals(-1, socket.getInputStream().read());
                }
            }
        });
    }

    @Test
    void officialProtocol_customQuerySpi_streamsGraphResultsAndRecoversAfterFailure() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")), "modern");
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        var a = new GraphValue.Vertex("modern/v:person:a", "a", List.of("person"), Map.of("name", "marko"));
        var b = new GraphValue.Vertex("modern/v:person:b", "b", List.of("person"), Map.of("name", "vadas"));
        var edge = new GraphValue.Edge("modern/e:knows:e", "e", "knows", a.elementId(), b.elementId(), Map.of("weight", 0.5));
        when(service.query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class))).thenAnswer(invocation -> {
            String query = invocation.getArgument(1);
            if (query.equals("invalid")) throw new IllegalArgumentException("无效查询");
            if (query.equals("graph")) return new GraphService.Result(1, List.of("a", "r", "p"),
                    List.of(List.of(a, edge, new GraphValue.Path(List.of(a, b), List.of(edge)))), false);
            return new GraphService.Result(1, List.of("value"), List.of(List.of(1L), List.of(2L), List.of(3L)), false);
        });
        withServer(service, session -> {
            assertEquals(List.of(1L, 2L, 3L), session.run("scalar").list(row -> row.get("value").asLong()));
            assertThrows(ClientException.class, () -> session.run("invalid").consume());
            assertEquals(3, session.run("scalar").list().size());
            var record = session.run("graph").single();
            assertEquals(a.elementId(), record.get("a").asNode().elementId());
            assertEquals(a.elementId(), record.get("r").asRelationship().startNodeElementId());
            assertEquals(1, record.get("p").asPath().length());
            assertEquals(b.elementId(), record.get("p").asPath().end().elementId());
            assertThrows(ClientException.class, session::beginTransaction);
        });
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
    void officialProtocol_realDoris_executesOurCompilerAndGraphService() throws Exception {
        String base = System.getenv("DORIS_TEST_URL");
        String name = "official_bolt_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = java.sql.DriverManager.getConnection(base, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
             var setup = connection.createStatement()) {
            setup.execute("CREATE DATABASE " + name);
            try {
                setup.execute("USE " + name);
                for (String sql : java.nio.file.Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                    if (!sql.isBlank()) setup.execute(sql);
                int options = base.indexOf('?');
                String address = options < 0 ? base : base.substring(0, options);
                String url = address.substring(0, address.lastIndexOf('/') + 1) + name
                        + (options < 0 ? "" : base.substring(options));
                Path state = java.nio.file.Files.createTempDirectory("ontograph-official-bolt-state-");
                try (var pool = new com.zaxxer.hikari.HikariDataSource()) {
                    pool.setJdbcUrl(url);
                    pool.setUsername(System.getenv("GRAPH_USER"));
                    pool.setPassword(System.getenv("GRAPH_PASSWORD"));
                    pool.setMaximumPoolSize(1);
                    pool.addDataSourceProperty("connectTimeout", "3000");
                    pool.addDataSourceProperty("socketTimeout", "10000");
                    var service = GraphServiceFixture.create(new com.fasterxml.jackson.databind.ObjectMapper(), state, pool, 2, new QueryMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 0));
                    service.verifyDoris();
                    service.publish("modern", Schema.load(Path.of("examples/modern/schema.json")));
                    withServer(service, session -> {
                        var rows = session.run("MATCH (:person {name:$name})-[:knows]->(n:person) RETURN n.name AS friend ORDER BY n.name",
                                Map.of("name", "marko")).list(row -> row.get("friend").asString());
                        assertEquals(List.of("josh", "vadas"), rows);
                        var record = session.run("MATCH p=(a:person {name:'vadas'})<-[r:knows]-(b:person) RETURN a,r,b,p").single();
                        assertEquals("marko", record.get("b").asNode().get("name").asString());
                        assertEquals(record.get("b").asNode().elementId(), record.get("r").asRelationship().startNodeElementId());
                        assertEquals(record.get("a").asNode().elementId(), record.get("p").asPath().start().elementId());
                        assertThrows(ClientException.class, () -> session.run("CREATE (n)").consume());
                        assertEquals(4L, session.run("MATCH (n:person) RETURN count(n) AS total").single().get("total").asLong());
                    });
                    setup.execute("CREATE VIEW slow_people AS SELECT person_id, full_name, age + CAST(SLEEP(15) AS INT) AS age FROM people");
                    var original = Schema.load(Path.of("examples/modern/schema.json"));
                    var vertices = new LinkedHashMap<>(original.vertices());
                    var person = vertices.get("person");
                    vertices.put("person", new Schema.Mapping("slow_people", person.id(), null, null, null, null, person.properties()));
                    service.publish("modern", new Schema(vertices, original.edges()));
                    withEndpoint(service, (port, official) -> {
                        for (boolean reset : List.of(true, false)) {
                            try (var client = new org.ontograph.bolt.RawBoltClient(port)) {
                                client.run("MATCH (n:person {name:'marko'}) RETURN n.age");
                                assertTrue(waitForDoris(setup.getConnection(), "slow_people", true), "慢查询未开始");
                                if (reset) {
                                    client.reset();
                                    int responses = 0;
                                    while (client.receive() != 0x70) assertTrue(++responses <= 3);
                                    client.run("MATCH (n:person) RETURN count(n) AS total");
                                    assertEquals(0x70, client.receive());
                                    client.pull();
                                    assertEquals(0x71, client.receive());
                                    assertEquals(0x70, client.receive());
                                }
                            }
                            assertTrue(waitForDoris(setup.getConnection(), "slow_people", false), "取消后慢查询仍在执行");
                            // maxPoolSize=1，成功再次借用同一个池证明清理完成且连接可继续工作。
                            try (var db = pool.getConnection(); var statement = db.createStatement(); var rows = statement.executeQuery("SELECT 1")) {
                                assertTrue(rows.next());
                                assertEquals(1, rows.getInt(1));
                            }
                        }
                        try (var client = new org.ontograph.bolt.RawBoltClient(port)) {
                            client.run("MATCH (n:person {name:'marko'}) RETURN n.age");
                            assertTrue(waitForDoris(setup.getConnection(), "slow_people", true));
                            official.stop();
                            assertTrue(waitForDoris(setup.getConnection(), "slow_people", false), "停机后慢查询仍在执行");
                        }
                    });
                    assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                } finally {
                    // 本用例独立创建的状态目录已包含历史与锁文件，只清理本目录，不跟随符号链接。
                    try (var files = java.nio.file.Files.walk(state)) {
                        for (var path : files.sorted(Comparator.reverseOrder()).toList())
                            java.nio.file.Files.deleteIfExists(path);
                    }
                }
            } finally {
                setup.execute("DROP DATABASE " + name);
            }
        }
    }

    private static boolean waitForDoris(java.sql.Connection monitor, String marker, boolean expected) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        do {
            boolean found = false;
            try (var statement = monitor.createStatement(); var rows = statement.executeQuery("SHOW FULL PROCESSLIST")) {
                while (rows.next()) {
                    String sql = rows.getString("Info");
                    if (sql != null && sql.contains(marker) && sql.contains("p_age")) found = true;
                }
            }
            if (found == expected) return true;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return false;
    }

    @Test
    void officialProtocol_resetDuringRun_cancelsJdbcAndRecoversConnection() throws Exception {
        for (boolean repeatedReset : List.of(false, true)) {
            var slow = new SlowQuery();
            withEndpoint(slow.service, (port, server) -> {
                try (var client = new org.ontograph.bolt.RawBoltClient(port)) {
                    client.run("slow");
                    assertTrue(slow.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    client.reset();
                    if (repeatedReset) client.reset();
                    assertTrue(slow.cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    int signature;
                    int count = 0;
                    do {
                        signature = client.receive();
                        assertTrue(++count <= 4, "RESET 未恢复就绪状态");
                    } while (signature != 0x70);
                    assertTrue(slow.finished.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    client.run("scalar");
                    assertEquals(0x70, client.receive());
                    client.pull();
                    assertEquals(0x71, client.receive());
                    assertEquals(0x70, client.receive());
                    verify(slow.statement).close();
                }
            });
        }
    }

    @Test
    void officialProtocol_disconnectDuringRun_cancelsJdbc() throws Exception {
        var slow = new SlowQuery();
        withEndpoint(slow.service, (port, server) -> {
            try (var client = new org.ontograph.bolt.RawBoltClient(port)) {
                client.run("slow");
                assertTrue(slow.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertTrue(slow.cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(slow.finished.await(5, java.util.concurrent.TimeUnit.SECONDS));
            verify(slow.statement).close();
        });
    }

    @Test
    void officialProtocol_shutdownDuringRun_cancelsJdbc() throws Exception {
        var slow = new SlowQuery();
        withEndpoint(slow.service, (port, server) -> {
            try (var client = new org.ontograph.bolt.RawBoltClient(port)) {
                client.run("slow");
                assertTrue(slow.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
                // 关闭连接器会中断活跃事务，外层 finally 再释放完整服务器生命周期。
                server.stop();
                assertTrue(slow.cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(slow.finished.await(5, java.util.concurrent.TimeUnit.SECONDS));
                verify(slow.statement).close();
            }
        });
    }

    private static final class SlowQuery {
        final GraphService service = mock(GraphService.class);
        final java.sql.PreparedStatement statement = mock(java.sql.PreparedStatement.class);
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch cancelled = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);

        SlowQuery() throws Exception {
            var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")), "modern");
            when(service.schema("modern")).thenReturn(Optional.of(schema));
            var connection = mock(java.sql.Connection.class);
            when(connection.prepareStatement("SELECT slow")).thenReturn(statement);
            when(statement.executeQuery()).thenAnswer(invocation -> {
                entered.countDown();
                if (!cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("取消未到达 JDBC");
                throw new java.sql.SQLException("查询已终止", "70100");
            });
            doAnswer(invocation -> {
                cancelled.countDown();
                return null;
            }).when(statement).cancel();
            when(service.query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class))).thenAnswer(invocation -> {
                if (invocation.<String>getArgument(1).equals("slow")) {
                    try {
                        Query.execute(connection, new Compiler.Plan("SELECT slow", List.of()), 5, invocation.getArgument(3));
                        throw new AssertionError("阻塞查询不应成功");
                    } finally {
                        finished.countDown();
                    }
                }
                return new GraphService.Result(1, List.of("value"), List.of(List.of(1L)), false);
            });
        }
    }

    @Test
    void officialProtocol_repeatedCloseAtHandshakeAndAuthenticatedStates_hasNoPipelineErrors() throws Exception {
        var service = new SlowQuery().service;
        withEndpoint(service, (port, server) -> {
            for (int i = 0; i < 12; i++) {
                try (var client = new org.ontograph.bolt.RawBoltClient(port)) {
                    client.run("scalar");
                    assertEquals(0x70, client.receive());
                    if (i % 2 == 0) {
                        client.pull();
                        assertEquals(0x71, client.receive());
                        assertEquals(0x70, client.receive());
                    }
                }
                try (var partial = new java.net.Socket("127.0.0.1", port)) {
                    partial.getOutputStream().write(new byte[]{0x60, 0x60});
                    partial.getOutputStream().flush();
                }
            }
        });
    }

    private static void withServer(GraphService service, Scenario scenario) throws Exception {
        withEndpoint(service, (port, server) -> {
            try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + port, AuthTokens.none(),
                    org.neo4j.driver.Config.builder().withFetchSize(1).build());
                 var session = driver.session(SessionConfig.forDatabase("modern"))) {
                driver.verifyConnectivity();
                scenario.run(session);
            }
        });
    }

    private static void withEndpoint(GraphService service, EndpointScenario scenario) throws Exception {
        var properties = new org.ontograph.bolt.BoltProperties();
        properties.setPort(0);
        properties.setDefaultGraph("modern");
        withEndpoint(service, properties, scenario);
    }

    private static void withEndpoint(GraphService service, org.ontograph.bolt.BoltProperties properties,
                                     EndpointScenario scenario) throws Exception {
        var server = new org.ontograph.bolt.BoltServer(service, properties);
        var pipelineLogger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("io.netty.channel");
        var pipelineErrors = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        pipelineErrors.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        pipelineErrors.start();
        pipelineLogger.addAppender(pipelineErrors);
        var internalLogger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.neo4j");
        var internalErrors = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        internalErrors.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        internalErrors.start();
        internalLogger.addAppender(internalErrors);
        Throwable originalFailure = null;
        try {
            server.start();
            int port = server.port();
            scenario.run(port, server);
        } catch (Exception | AssertionError error) {
            originalFailure = error;
            throw error;
        } finally {
            server.stop();
            pipelineLogger.detachAppender(pipelineErrors);
            pipelineErrors.stop();
            internalLogger.detachAppender(internalErrors);
            internalErrors.stop();
            try {
                assertAll(
                        () -> assertTrue(pipelineErrors.list.isEmpty(), () -> "异步管线异常数=" + pipelineErrors.list.size()
                                + "，首批=" + pipelineErrors.list.stream().limit(3).toList()),
                        () -> assertTrue(internalErrors.list.stream().noneMatch(event ->
                                event.getFormattedMessage().contains("Failed to publish") || event.getThrowableProxy() != null
                                        && containsAssertion(event.getThrowableProxy())), () -> "内部关闭异常：" + internalErrors.list));
            } catch (AssertionError cleanup) {
                if (originalFailure != null) originalFailure.addSuppressed(cleanup);
                else throw cleanup;
            }
        }
    }

    private interface EndpointScenario {
        void run(int port, org.ontograph.bolt.BoltServer server) throws Exception;
    }

    private interface Scenario {
        void run(org.neo4j.driver.Session session) throws Exception;
    }

    private static boolean containsAssertion(ch.qos.logback.classic.spi.IThrowableProxy error) {
        return error != null && (error.getClassName().equals(AssertionError.class.getName()) || containsAssertion(error.getCause()));
    }
}
