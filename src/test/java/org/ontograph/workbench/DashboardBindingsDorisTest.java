package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.GraphServerTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 绑定卡片真实执行、跨版本口径隔离和候选试跑/采用，仅使用随机Doris测试库。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class DashboardBindingsDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    static final String Q = DashboardBindingsTest.QUERY, B = DashboardBindingsTest.BOARD;

    WorkbenchDocuments.Card card(String id) {
        return new WorkbenchDocuments.Card(id, id, "example", null, id.equals("a") ? "{\"name\":\"josh\"}" : "{}", "table", 6, 320, Q, 1L, null, null);
    }

    @Test
    void dashboards_pinRevisionRequirePerCardConfirmationAndExplicitUpgradePersistSeparately() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            setup.execute("CREATE VIEW people_mirror AS SELECT * FROM people");
            var http = new WorkbenchDorisTest();
            http.state = state;
            String root = "/workbench/api/graphs/example", board = root + "/dashboards/" + B, a = board + "/cards/a", b = board + "/cards/b";
            try (var server = http.start(url)) {
                String schema = GraphFixtures.read(Path.of("examples/modern/schema.json"));
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", schema, true, 200);
                var content = new QueryAssets.Content("人员", null, "MATCH (n:person {name:$name}) RETURN n.name", Map.of("name", new QueryAssets.Parameter(QueryAssets.Type.STRING, true, "\"marko\"")));
                http.call(server, "PUT", root + "/queries/" + Q, json.writeValueAsString(Map.of("expectedRevision", 0, "mappingVersion", 1, "content", content)), true, 200);
                http.call(server, "GET", root + "/dashboards", "", false, 401);
                http.call(server, "PUT", board, "{}", false, 401);
                http.call(server, "POST", a + "/execute", "{}", false, 401);
                var cards = new WorkbenchDocuments.Dashboard("人员看板", List.of(card("a"), card("b")));
                var save = json.writeValueAsString(Map.of("expectedRevision", 0, "content", cards));
                assertEquals(1, http.call(server, "PUT", board, save, true, 200).get("revision").asInt());
                http.call(server, "PUT", board, save, true, 409);
                assertEquals("josh", http.call(server, "POST", a + "/execute", "{\"expectedRevision\":1}", true, 200).at("/rows/0/0").asText());
                assertEquals("marko", http.call(server, "POST", b + "/execute", "{\"expectedRevision\":1}", true, 200).at("/rows/0/0").asText());
                http.call(server, "POST", a + "/execute", "{}", true, 400);
                assertEquals("vadas", http.call(server, "POST", a + "/execute", json.writeValueAsString(Map.of("expectedRevision", 1, "parameters", "{\"name\":\"vadas\"}")), true, 200).at("/rows/0/0").asText());
                var changed = (ObjectNode) json.readTree(schema);
                ((ObjectNode) changed.at("/vertices/person")).put("table", "people_mirror");
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=1", changed.toString(), true, 200);
                var inspection = http.call(server, "POST", a + "/inspect", "{}", true, 200);
                assertFalse(inspection.get("executable").asBoolean());
                assertEquals("REVIEW_REQUIRED", inspection.at("/query/status").asText());
                http.call(server, "POST", a + "/execute", "{\"expectedRevision\":1}", true, 409);
                String digest = inspection.at("/query/bindingDigest").asText();
                var confirm = json.writeValueAsString(Map.of("expectedRevision", 1, "mappingVersion", 2, "bindingDigest", digest));
                assertEquals(2, http.call(server, "POST", a + "/confirm", confirm, true, 200).get("revision").asInt());
                http.call(server, "POST", a + "/execute", "{\"expectedRevision\":1}", true, 409);
                assertEquals(2, http.call(server, "POST", a + "/execute", "{\"expectedRevision\":2}", true, 200).get("version").asInt());
                http.call(server, "POST", b + "/execute", "{\"expectedRevision\":2}", true, 409);
                // 确认信息不能从另一卡片复制到普通PUT里。
                var forged = (ObjectNode) http.call(server, "GET", board, "", true, 200);
                var fake = (ObjectNode) forged.at("/content/cards/1");
                fake.put("confirmedVersion", 2);
                fake.put("confirmedBinding", digest);
                http.call(server, "PUT", board, json.writeValueAsString(Map.of("expectedRevision", 2, "content", forged.get("content"))), true, 400);
                var updated = new QueryAssets.Content("年龄", null, "MATCH (n:person {name:$name}) RETURN n.age", content.parameters());
                http.call(server, "PUT", root + "/queries/" + Q, json.writeValueAsString(Map.of("expectedRevision", 1, "mappingVersion", 2, "content", updated)), true, 200);
                assertEquals(1, http.call(server, "GET", board, "", true, 200).at("/content/cards/0/queryRevision").asInt());
                var preview = http.call(server, "POST", a + "/upgrade/preview", "{\"expectedRevision\":2,\"revision\":2}", true, 200);
                var adopt = json.writeValueAsString(Map.of("expectedRevision", 2, "revision", 2, "mappingVersion", 2, "bindingDigest", preview.at("/inspection/bindingDigest").asText()));
                assertEquals(32, http.call(server, "POST", a + "/upgrade/trial", adopt, true, 200).at("/rows/0/0").asInt());
                assertEquals(1, http.call(server, "GET", board, "", true, 200).at("/content/cards/0/queryRevision").asInt());
                assertEquals(3, http.call(server, "POST", a + "/upgrade", adopt, true, 200).get("revision").asInt());
                http.call(server, "POST", a + "/upgrade", adopt, true, 409);
                assertEquals(32, http.call(server, "POST", a + "/execute", "{\"expectedRevision\":3}", true, 200).at("/rows/0/0").asInt());
                var defaults = new WorkbenchDocuments.Dashboard("旧默认看板", List.of());
                http.call(server, "PUT", root + "/dashboard", json.writeValueAsString(Map.of("expectedRevision", 0, "content", defaults)), true, 200);
                assertEquals("旧默认看板", http.call(server, "GET", root + "/dashboards/default", "", true, 200).at("/content/title").asText());
                var page = http.call(server, "GET", root + "/dashboards?limit=1", "", true, 200);
                assertEquals(B, page.at("/items/0/id").asText());
                assertEquals("default", http.call(server, "GET", root + "/dashboards?after=" + B, "", true, 200).at("/items/0/id").asText());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
            try (var server = http.start(url)) {
                assertEquals(2, http.call(server, "GET", board, "", true, 200).at("/content/cards/0/queryRevision").asInt());
                assertEquals(1, http.call(server, "GET", board, "", true, 200).at("/content/cards/1/queryRevision").asInt());
                assertEquals(1, http.call(server, "GET", root + "/dashboard", "", true, 200).get("revision").asInt());
            }
        });
    }
}
