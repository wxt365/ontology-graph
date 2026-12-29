package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

import com.fasterxml.jackson.databind.*;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServer;
import org.ontograph.GraphServerTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 HTTP 验证工作台认证、CAS 保存、重启回读和 Doris 目录浏览。
 */
public @EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class WorkbenchDorisTest {
    public @TempDir Path state;
    final ObjectMapper json = new ObjectMapper();
    public final HttpClient client = HttpClient.newHttpClient();
    public final String auth = "Basic " + Base64.getEncoder().encodeToString("workbench:test-password".getBytes(StandardCharsets.UTF_8));

    @Test
    void workbench_authenticatedLifecycleAndMetadata_keepPublishSeparateAndReload() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            String draft = json.writeValueAsString(Map.of("expectedRevision", 0, "content", WorkbenchStoreTest.draft()));
            String board = json.writeValueAsString(Map.of("expectedRevision", 0, "content", WorkbenchStoreTest.board("{\"id\":170141183460469231731687303715884105727}")));
            try (var server = start(url)) {
                assertTrue(call(server, "GET", "/workbench/api/bootstrap", "", false, 200).get("requiresAuthentication").asBoolean());
                for (String path : List.of("/workbench/api/graphs", "/workbench/api/graphs/alpha/draft", "/workbench/api/graphs/alpha/dashboard", "/workbench/api/catalog/tables", "/workbench/api/catalog/tables/people/columns"))
                    call(server, "GET", path, "", false, 401);
                call(server, "PUT", "/workbench/api/graphs/alpha/draft", draft, false, 401);
                call(server, "GET", "/workbench/api/graphs/alpha/draft", "", true, 404);
                assertEquals(1, call(server, "PUT", "/workbench/api/graphs/alpha/draft", draft, true, 200).get("revision").asInt());
                call(server, "PUT", "/workbench/api/graphs/alpha/draft", draft, true, 409);
                call(server, "PUT", "/workbench/api/graphs/alpha/draft", "{\"expectedRevision\":\"1\",\"content\":null}", true, 400);
                call(server, "PUT", "/workbench/api/graphs/alpha/draft", "{\"expectedRevision\":1,\"unknown\":true,\"content\":null}", true, 400);
                call(server, "PUT", "/workbench/api/graphs/alpha/draft", "null", true, 400);
                call(server, "PUT", "/workbench/api/graphs/alpha/draft", " ".repeat(1024 * 1024 + 1), true, 413);
                call(server, "GET", "/graphs/alpha/schema", "", true, 404);
                call(server, "PUT", "/workbench/api/graphs/alpha/dashboard", board, true, 200);
                call(server, "PUT", "/workbench/api/graphs/alpha/dashboard", board, true, 409);
                String schema = GraphFixtures.read(Path.of("examples/modern/schema.json"));
                call(server, "PUT", "/graphs/beta/schema?expectedVersion=0", schema, true, 200);
                var page = call(server, "GET", "/workbench/api/graphs?limit=1", "", true, 200);
                assertEquals("alpha", page.at("/items/0/graph").asText());
                assertEquals("alpha", page.get("nextAfter").asText());
                assertEquals(0, page.at("/items/0/publishedVersion").asInt());
                page = call(server, "GET", "/workbench/api/graphs?limit=1&after=alpha", "", true, 200);
                assertEquals("beta", page.at("/items/0/graph").asText());
                assertEquals(1, page.at("/items/0/publishedVersion").asInt());
                assertTrue(page.get("nextAfter").isNull());
                call(server, "GET", "/workbench/api/graphs?limit=101", "", true, 400);
                String location = "?catalog=internal&database=" + GraphFixtures.database();
                call(server, "GET", "/workbench/api/catalog/tables", "", true, 400);
                var tables = call(server, "GET", "/workbench/api/catalog/tables" + location + "&search=peo&limit=10", "", true, 200);
                assertTrue(tables.isArray());
                assertTrue(tables.toString().contains("people"), tables.toString());
                assertTrue(call(server, "GET", "/workbench/api/catalog/tables" + location + "&search=%25", "", true, 200).isEmpty(), "通配符必须按字面值转义");
                var columns = call(server, "GET", "/workbench/api/catalog/tables/people/columns" + location, "", true, 200);
                assertTrue(columns.toString().contains("name"));
                call(server, "GET", "/workbench/api/catalog/tables/absent/columns" + location, "", true, 400);
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
            try (var server = start(url)) {
                assertEquals(1, call(server, "GET", "/workbench/api/graphs/alpha/draft", "", true, 200).get("revision").asInt());
                assertTrue(call(server, "GET", "/workbench/api/graphs/alpha/dashboard", "", true, 200).at("/content/cards/0/parameters").asText().contains("170141183460469231731687303715884105727"));
                assertEquals(2, call(server, "GET", "/workbench/api/graphs", "", true, 200).get("items").size());
            }
        });
    }

    public ServletWebServerApplicationContext start(String url) {
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class, "--server.port=0", "--management.server.port=0", "--graph.bolt.enabled=false",
                "--graph.http.username=workbench", "--graph.http.password=test-password", "--graph.state-dir=" + state, "--graph.jdbc-url=" + url,
                "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration", "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    public ServletWebServerApplicationContext startWithBolt(String url) {
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class, "--server.port=0", "--management.server.port=0",
                "--graph.bolt.enabled=true", "--graph.bolt.port=0", "--graph.http.username=workbench", "--graph.http.password=test-password",
                "--graph.state-dir=" + state, "--graph.jdbc-url=" + url,
                "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration", "--spring.main.banner-mode=off",
                "--logging.level.root=WARN", "--logging.level.org.ontograph.bolt=DEBUG");
    }

    public JsonNode call(ServletWebServerApplicationContext server, String method, String path, String body, boolean authenticated, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authenticated) request.header("Authorization", auth);
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
