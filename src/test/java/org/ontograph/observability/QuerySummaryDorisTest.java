package org.ontograph.observability;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServerTest;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;
import org.ontograph.workbench.WorkbenchDorisTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 复用现有Doris的随机库核对执行策略和实际层工作量；不启动数据库或运行持续负载。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class QuerySummaryDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();

    String status(String id) {
        return "/workbench/api/graphs/example/executions/" + id;
    }

    record Executed(JsonNode result, JsonNode summary) {
    }

    Executed run(WorkbenchDorisTest http, ServletWebServerApplicationContext server, String cypher) throws Exception {
        String id = UUID.randomUUID().toString(), path = "/graphs/example/query";
        http.call(server, "PUT", status(id), "{\"path\":\"" + path + "\"}", true, 200);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path)).timeout(Duration.ofSeconds(15))
                .header("Authorization", http.auth).header("Content-Type", "application/json").header(HttpExecutions.HEADER, id)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("cypher", cypher)))).build();
        var response = http.client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        var result = json.readTree(response.body());
        var summary = http.call(server, "GET", status(id) + "/summary", "", true, 200);
        assertEquals("SUCCEEDED", summary.at("/execution/state").asText());
        assertEquals(result.get("rows").size(), summary.at("/query/returnedRows").asInt());
        assertTrue(summary.at("/query/dorisScannedRows").isNull());
        assertEquals(0, summary.at("/query/profiledStatements").asInt());
        assertEquals(summary, http.call(server, "GET", status(id) + "/summary", "", true, 200), "重复读取不重跑也不继续增加已结束摘要的耗时");
        http.call(server, "GET", status(id) + "/summary", "", false, 401);
        var wrong = http.client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + status(id) + "/summary"))
                .header("Authorization", http.auth).header(HttpExecutions.INSTANCE_HEADER, "other-instance").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(409, wrong.statusCode());
        for (String secret : List.of("MATCH", "marko", "people", "SELECT", "source_id", "jdbc:mysql"))
            assertFalse(summary.toString().contains(secret), secret);
        return new Executed(result, summary);
    }

    @Test
    void realStrategiesAndLayerBudget_preserveCorrectResultsAndPartialWork() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), true, 200);
                var directRun = run(http, server, "MATCH (a:person {name:'marko'})-[:knows]->(b:person)-[:created]->(c:software) RETURN count(*)");
                var direct = directRun.summary();
                assertEquals(2, directRun.result().at("/rows/0/0").asInt());
                assertEquals("sql", direct.at("/query/mode").asText());
                assertEquals("FIXED_UP_TO_THREE_SEGMENTS", direct.at("/query/reason").asText());
                assertEquals(1, direct.at("/query/sqlExecutions").asInt());
                assertTrue(direct.at("/query/layers").isEmpty());
                var frontierRun = run(http, server, "MATCH p=(a:person {name:'marko'})-[:knows*1..2]->(b:person) RETURN p");
                var frontier = frontierRun.summary();
                assertEquals(2, frontierRun.result().get("rows").size());
                assertEquals("frontier", frontier.at("/query/mode").asText());
                assertEquals("VARIABLE_RELATIONSHIP", frontier.at("/query/reason").asText());
                assertEquals(2, frontier.at("/query/layers").size());
                assertEquals(1, frontier.at("/query/layers/0/inputVertices").asInt());
                assertEquals(2, frontier.at("/query/layers/0/adjacencyRecords").asInt());
                assertEquals(1, frontier.at("/query/layers/0/adjacencyBatches").asInt());
                assertEquals(2, frontier.at("/query/layers/1/inputVertices").asInt());
                assertEquals("EDGE_RECORDS", frontier.at("/query/layers/0/recordKind").asText());
                assertFalse(frontier.at("/query/backfillMs").isNull());
                var bfsRun = run(http, server, "MATCH (a:person {name:'marko'}),(b:person {name:'josh'}),p=shortestPath((a)-[:knows*]->(b)) RETURN p,length(p)");
                var bfs = bfsRun.summary();
                assertEquals(1, bfsRun.result().at("/rows/0/1").asInt());
                assertEquals("shortest", bfs.at("/query/mode").asText());
                assertEquals("SHORTEST_HOPS", bfs.at("/query/reason").asText());
                assertEquals("BFS_GROUPED_RECORDS", bfs.at("/query/layers/0/recordKind").asText());
                assertTrue(bfs.at("/query/layers/0/targetFound").asBoolean());
                var original = server.getBean(GraphService.class).schema("example").orElseThrow();
                var limited = GraphServiceFixture.create(json, state.resolve("limited"), server.getBean(HikariDataSource.class), 8, server.getBean(QueryMetrics.class),
                        new TraversalLimits(16, 1000, 1, 20000, 1000, 128, 5000));
                var registry = server.getBean(HttpExecutions.class);
                String id = UUID.randomUUID().toString();
                registry.reserve("example", id, "workbench", "/graphs/example/query");
                assertThrows(Query.TraversalLimit.class, () -> registry.run("example", id, "workbench", "/graphs/example/query", c -> limited.query(original,
                        "MATCH p=(a:person {name:'marko'})-[:knows*1..2]->(b:person) RETURN p", Map.of(), c)));
                var failed = http.call(server, "GET", status(id) + "/summary", "", true, 200);
                assertEquals("FAILED", failed.at("/execution/state").asText());
                assertEquals("execute", failed.at("/query/failure/stage").asText());
                assertEquals(1, failed.at("/query/failure/layer").asInt());
                assertEquals(1, failed.at("/query/failure/limit/maximum").asInt());
                assertEquals(2, failed.at("/query/layers/0/adjacencyRecords").asInt());
                assertFalse(failed.at("/query/layers/0/completed").asBoolean());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }
}
