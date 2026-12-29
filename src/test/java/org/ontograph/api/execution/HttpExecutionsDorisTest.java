package org.ontograph.api.execution;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServerTest;
import org.ontograph.metadata.Schema;
import org.ontograph.workbench.WorkbenchDorisTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 原有查询接口使用可选标识贯通真实Doris取消；确认后校验SQL消失、连接归还及再次借用。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class HttpExecutionsDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();

    HttpRequest request(ServletWebServerApplicationContext server, String path, String id, String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path)).timeout(Duration.ofSeconds(15)).header("Authorization", new WorkbenchDorisTest().auth).header("Content-Type", "application/json").header(HttpExecutions.HEADER, id).POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    @Test
    void trackedCancellation_realQueryStopsAndTerminalSuccessCannotBeReexecuted() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String table = "slow_" + UUID.randomUUID().toString().replace("-", "");
            setup.execute("CREATE VIEW " + table + " AS SELECT number AS id,SLEEP(15) AS delayed FROM numbers(\"number\"=\"1\")");
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url); var monitor = DriverManager.getConnection(url, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"))) {
                var schema = new Schema(Map.of("V", GraphFixtures.mapping(table, "id", null, null, null, null, Map.of("wait", "delayed"))), Map.of());
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                String id = UUID.randomUUID().toString(), path = "/graphs/example/query", status = "/workbench/api/graphs/example/executions/" + id;
                http.call(server, "PUT", status, json.writeValueAsString(Map.of("path", path)), false, 401);
                http.call(server, "PUT", status, json.writeValueAsString(Map.of("path", path)), true, 200);
                http.call(server, "POST", status + "/cancel", "{}", false, 401);
                var future = http.client.sendAsync(request(server, path, id, "{\"cypher\":\"MATCH (n:V) RETURN n.wait\"}"), HttpResponse.BodyHandlers.ofString());
                try {
                    assertTrue(waitForQuery(monitor, table, true, 5000), "未观察到真实Doris扫描执行");
                    assertEquals("RUNNING", http.call(server, "GET", status, "", true, 200).get("state").asText());
                    var repeated = http.client.send(request(server, path, id, "{\"cypher\":\"MATCH (n:V) RETURN n.wait\"}"), HttpResponse.BodyHandlers.ofString());
                    assertEquals(409, repeated.statusCode());
                    String cancelState = http.call(server, "POST", status + "/cancel", "{}", true, 200).get("state").asText();
                    assertTrue(Set.of("CANCEL_REQUESTED", "CANCELLED").contains(cancelState));
                    var response = future.get(3, TimeUnit.SECONDS);
                    assertEquals(409, response.statusCode(), response.body());
                    assertEquals("QUERY_CANCELLED", json.readTree(response.body()).get("code").asText());
                    assertEquals("CANCELLED", http.call(server, "GET", status, "", true, 200).get("state").asText());
                    assertTrue(waitForQuery(monitor, table, false, 3000), "取消后Doris仍有该扫描");
                    assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
                } finally {
                    http.call(server, "POST", status + "/cancel", "{}", true, 200);
                }
                String early = UUID.randomUUID().toString(), earlyPath = "/workbench/api/graphs/example/executions/" + early;
                http.call(server, "PUT", earlyPath, json.writeValueAsString(Map.of("path", path)), true, 200);
                http.call(server, "POST", earlyPath + "/cancel", "{}", true, 200);
                assertEquals(409, http.client.send(request(server, path, early, "{\"cypher\":\"MATCH (n:V) RETURN n.wait\"}"), HttpResponse.BodyHandlers.ofString()).statusCode());
                String success = UUID.randomUUID().toString(), successPath = "/workbench/api/graphs/example/executions/" + success;
                http.call(server, "PUT", successPath, json.writeValueAsString(Map.of("path", path)), true, 200);
                var response = http.client.send(request(server, path, success, "{\"cypher\":\"MATCH (n:V) RETURN count(n)\"}"), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
                assertEquals("SUCCEEDED", http.call(server, "POST", successPath + "/cancel", "{}", true, 200).get("state").asText());
                assertEquals(409, http.client.send(request(server, path, success, "{\"cypher\":\"MATCH (n:V) RETURN count(n)\"}"), HttpResponse.BodyHandlers.ofString()).statusCode());
                http.call(server, "GET", successPath, "", false, 401);
                http.call(server, "GET", "/workbench/api/graphs/other/executions/" + success, "", true, 404);
                assertFalse(http.call(server, "GET", successPath, "", true, 200).toString().contains("MATCH"));
            }
        });
    }

    @Test
    void contextClosing_cancelsTrackedHttpBeforeGracefulShutdownWait() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String table = "shutdown_" + UUID.randomUUID().toString().replace("-", "");
            setup.execute("CREATE VIEW " + table + " AS SELECT number AS id,SLEEP(15) AS delayed FROM numbers(\"number\"=\"1\")");
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url); var monitor = DriverManager.getConnection(url, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD")); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var schema = new Schema(Map.of("V", GraphFixtures.mapping(table, "id", null, null, null, null, Map.of("wait", "delayed"))), Map.of());
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                String id = UUID.randomUUID().toString(), path = "/graphs/example/query", status = "/workbench/api/graphs/example/executions/" + id;
                http.call(server, "PUT", status, json.writeValueAsString(Map.of("path", path)), true, 200);
                var registry = server.getBean(HttpExecutions.class);
                var pending = http.client.sendAsync(request(server, path, id, "{\"cypher\":\"MATCH (n:V) RETURN n.wait\"}"), HttpResponse.BodyHandlers.ofString());
                assertTrue(waitForQuery(monitor, table, true, 5000));
                var closing = executor.submit(server::close);
                try {
                    var response = pending.get(3, TimeUnit.SECONDS);
                    assertEquals(409, response.statusCode(), response.body());
                } catch (java.util.concurrent.ExecutionException e) {
                    assertInstanceOf(java.io.IOException.class, e.getCause());
                } catch (java.util.concurrent.TimeoutException error) {
                    // 保持原3秒断言，失败时保留原状态及含虚拟线程的完整栈，不靠放宽期限掩盖关闭顺序问题。
                    System.err.println("关闭超时执行状态：" + registry.status("example", id, "workbench"));
                    var dump = java.nio.file.Files.createTempFile("ontograph-http-shutdown-", ".json");
                    var diagnostic = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "jcmd").toString(), Long.toString(ProcessHandle.current().pid()), "Thread.dump_to_file", "-overwrite", "-format=json", dump.toString()).inheritIO().start();
                    if (!diagnostic.waitFor(3, TimeUnit.SECONDS)) diagnostic.destroyForcibly();
                    System.err.println("关闭超时线程栈：" + dump);
                    throw error;
                }
                closing.get(20, TimeUnit.SECONDS);
                assertEquals(HttpExecutions.State.CANCELLED, registry.status("example", id, "workbench").state());
                assertTrue(waitForQuery(monitor, table, false, 3000));
            }
        });
    }

    private static boolean waitForQuery(Connection db, String marker, boolean expected, int timeout) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        do {
            boolean found = false;
            try (var statement = db.createStatement()) {
                statement.setQueryTimeout(2);
                try (var rows = statement.executeQuery("SHOW FULL PROCESSLIST")) {
                    while (rows.next()) {
                        String info = rows.getString("Info");
                        if (info != null && info.contains(marker)) found = true;
                    }
                }
            }
            if (found == expected) return true;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return false;
    }
}
