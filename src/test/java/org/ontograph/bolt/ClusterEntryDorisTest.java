package org.ontograph.bolt;

import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对显式提供的隔离集群运行；通过HAProxy实际连接计数定位旧Bolt连接的原节点。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_CLUSTER_DISPOSABLE", matches = "true")
class ClusterEntryDorisTest {
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    String env(String key) {
        return Objects.requireNonNull(System.getenv(key), key);
    }

    void command(String node, String action) throws Exception {
        String url = env("GRAPH_TEST_CLUSTER_MANAGEMENT_" + node.toUpperCase(Locale.ROOT).replace('-', '_')) + "/actuator/graphcluster";
        var response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"" + action + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(action.equals("DRAIN") ? "DRAINING" : "READY", json.readTree(response.body()).get("state").asText());
    }

    List<Map<String, String>> stats() throws Exception {
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(Path.of(env("GRAPH_TEST_CLUSTER_STATS_SOCKET"))));
            var request = ByteBuffer.wrap("show stat\n".getBytes(StandardCharsets.UTF_8));
            while (request.hasRemaining()) channel.write(request);
            channel.shutdownOutput();
            var result = new java.io.ByteArrayOutputStream();
            var buffer = ByteBuffer.allocate(8192);
            while (channel.read(buffer) >= 0) {
                buffer.flip();
                result.write(buffer.array(), 0, buffer.remaining());
                buffer.clear();
            }
            var lines = result.toString(StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank()).toList();
            assertFalse(lines.isEmpty());
            String[] headers = lines.getFirst().replaceFirst("^# ", "").split(",", -1);
            var rows = new ArrayList<Map<String, String>>();
            for (var line : lines.subList(1, lines.size())) {
                String[] values = line.split(",", -1);
                var row = new HashMap<String, String>();
                for (int i = 0; i < Math.min(headers.length, values.length); i++) row.put(headers[i], values[i]);
                rows.add(row);
            }
            return rows;
        }
    }

    @Test
    void tcpEntry_drainingKeepsAcceptedPullRejectsNewRunAndRoutesNewConnectionsToHealthyNode() throws Exception {
        String uri = env("GRAPH_TEST_CLUSTER_BOLT_URI"), graph = env("GRAPH_TEST_CLUSTER_GRAPH");
        assertTrue(graph.startsWith("route-"));
        String owner = null;
        var auth = AuthTokens.basic(env("GRAPH_TEST_CLUSTER_BOLT_USER"), env("GRAPH_TEST_CLUSTER_BOLT_PASSWORD"));
        var config = Config.builder().withMaxConnectionPoolSize(1).withFetchSize(1).build();
        try (var driver = GraphDatabase.driver(uri, auth, config); var session = driver.session(SessionConfig.forDatabase(graph))) {
            var pending = session.run("MATCH (p:person) RETURN p.name");
            pending.next();
            var candidates = stats().stream().filter(row -> "graph_bolt_nodes".equals(row.get("pxname")) && row.getOrDefault("svname", "").startsWith("node-") && Integer.parseInt(row.get("scur")) > 0).toList();
            assertEquals(1, candidates.size(), "隔离测试只能有本次驱动的一条Bolt连接");
            owner = candidates.getFirst().get("svname");
            command(owner, "DRAIN");
            assertEquals(3, pending.list().size(), "排空不能截断旧连接已经接受的结果消费");
            assertThrows(org.neo4j.driver.exceptions.TransientException.class, () -> session.run("MATCH (p:person) RETURN count(*)").consume());
            long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            String selected = owner;
            while (stats().stream().anyMatch(row -> "graph_bolt_nodes".equals(row.get("pxname")) && selected.equals(row.get("svname")) && !row.getOrDefault("status", "").startsWith("DOWN"))) {
                if (System.nanoTime() > deadline) fail("统一入口未在观察窗口内摘除排空节点");
                Thread.sleep(100);
            }
            try (var fresh = GraphDatabase.driver(uri, auth, config); var other = fresh.session(SessionConfig.forDatabase(graph))) {
                assertEquals(4, other.run("MATCH (p:person) RETURN count(*) AS total").single().get("total").asLong());
                assertTrue(stats().stream().anyMatch(row -> "graph_bolt_nodes".equals(row.get("pxname")) && !selected.equals(row.get("svname")) && row.getOrDefault("svname", "").startsWith("node-") && Integer.parseInt(row.get("scur")) > 0));
            }
        } finally {
            if (owner != null) command(owner, "RESUME");
        }
    }
}
