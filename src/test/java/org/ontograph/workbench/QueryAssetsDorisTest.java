package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.GraphServerTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 复用现有Doris随机库，只读查询资产执行及元数据检查，不重启数据库。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class QueryAssetsDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    static final String ID = QueryAssetsTest.ID;

    String save(long revision, long mapping, String name, String cypher, Map<String, QueryAssets.Parameter> parameters) throws Exception {
        return json.writeValueAsString(Map.of("expectedRevision", revision, "mappingVersion", mapping, "content", new QueryAssets.Content(name, "说明", cypher, parameters)));
    }

    @Test
    void assets_strictApiHistoryMappingReviewAndExecution_keepActualRevisionAndVersion() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            setup.execute("CREATE VIEW people_mirror AS SELECT * FROM people");
            var http = new WorkbenchDorisTest();
            http.state = state;
            String root = "/workbench/api/graphs/example/queries", path = root + "/" + ID;
            String cypher = "MATCH (n:person {name:$name}) RETURN n.name,n.age";
            var defs = Map.of("name", new QueryAssets.Parameter(QueryAssets.Type.STRING, true, "\"marko\""));
            try (var server = http.start(url)) {
                String schema = GraphFixtures.read(Path.of("examples/modern/schema.json"));
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", schema, true, 200);
                for (String method : List.of("GET", "PUT")) http.call(server, method, path, "{}", false, 401);
                http.call(server, "POST", path + "/execute", "{}", false, 401);
                var first = http.call(server, "PUT", path, save(0, 1, "按姓名查询", cypher, defs), true, 200);
                assertEquals(1, first.get("revision").asInt());
                assertEquals(Set.of("person"), json.convertValue(first.at("/validation/bindings/vertices"), Map.class).keySet());
                http.call(server, "PUT", path, save(0, 1, "冲突", cypher, defs), true, 409);
                http.call(server, "PUT", path, save(1, 1, "非法", "CREATE (n)", Map.of()), true, 400);
                http.call(server, "PUT", path, save(1, 1, "未声明", cypher, Map.of()), true, 400);
                for (String bad : List.of(save(1, 1, "非法", cypher, defs).replace("\"required\":true", "\"required\":\"true\""),
                        save(1, 1, "非法", cypher, defs).replace("\"type\":\"STRING\"", "\"type\":0")))
                    http.call(server, "PUT", path, bad, true, 400);
                var run = json.writeValueAsString(Map.of("revision", 1, "mappingVersion", 1, "parameters", "{}"));
                assertEquals("READY", http.call(server, "POST", path + "/inspect", run, true, 200).get("status").asText());
                var result = http.call(server, "POST", path + "/execute", run, true, 200);
                assertEquals("marko", result.at("/rows/0/0").asText());
                assertEquals(29, result.at("/rows/0/1").asInt());
                http.call(server, "POST", path + "/execute", run.replace("{}", "{\\\"name\\\":null}"), true, 400);
                http.call(server, "PUT", path, save(1, 1, "新名称", cypher, defs), true, 200);
                assertEquals("按姓名查询", http.call(server, "GET", path + "?revision=1", "", true, 200).at("/content/name").asText());
                assertEquals(2, http.call(server, "GET", path + "/history?limit=1", "", true, 200).at("/items/0/revision").asInt());
                assertEquals(1, http.call(server, "GET", root + "?limit=1", "", true, 200).get("items").size());
                assertTrue(http.call(server, "GET", root + "?after=" + ID, "", true, 200).get("items").isEmpty());
                var changed = (ObjectNode) json.readTree(schema);
                ((ObjectNode) changed.at("/vertices/software/properties")).remove("lang");
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=1", changed.toString(), true, 200);
                run = run.replace("\"mappingVersion\":1", "\"mappingVersion\":2");
                assertEquals("READY", http.call(server, "POST", path + "/inspect", run, true, 200).get("status").asText());
                ((ObjectNode) changed.at("/vertices/person")).put("table", "people_mirror");
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=2", changed.toString(), true, 200);
                run = run.replace("\"mappingVersion\":2", "\"mappingVersion\":3");
                var review = http.call(server, "POST", path + "/inspect", run, true, 200);
                assertEquals("REVIEW_REQUIRED", review.get("status").asText());
                http.call(server, "POST", path + "/execute", run, true, 409);
                var accepted = (ObjectNode) json.readTree(run);
                accepted.put("acceptedBinding", review.get("bindingDigest").asText());
                assertEquals(3, http.call(server, "POST", path + "/execute", accepted.toString(), true, 200).get("version").asInt());
                setup.execute("CREATE OR REPLACE VIEW people_mirror AS SELECT person_id, CAST(age AS BIGINT) AS full_name, age FROM people");
                assertEquals("NEEDS_REPAIR", http.call(server, "POST", path + "/inspect", run, true, 200).get("status").asText(), "同一映射版本下的原生列类型变化也须发现");
                http.call(server, "POST", path + "/execute", accepted.toString(), true, 409);
                setup.execute("CREATE OR REPLACE VIEW people_mirror AS SELECT * FROM people");
                ((ObjectNode) changed.at("/vertices/person/properties")).remove("name");
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=3", changed.toString(), true, 200);
                run = run.replace("\"mappingVersion\":3", "\"mappingVersion\":4");
                assertEquals("NEEDS_REPAIR", http.call(server, "POST", path + "/inspect", run, true, 200).get("status").asText());
                http.call(server, "POST", path + "/execute", run, true, 409);
                http.call(server, "PUT", path, save(2, 3, "旧版本", cypher, defs), true, 409);
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
            try (var server = http.start(url)) {
                assertEquals(2, http.call(server, "GET", path, "", true, 200).get("revision").asInt());
                assertEquals(1, http.call(server, "GET", path + "?revision=1", "", true, 200).get("revision").asInt());
            }
        });
    }
}
