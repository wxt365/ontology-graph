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
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServerTest;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class ModelComparisonDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();

    WorkbenchDocuments.Draft draft(long base, String name) throws Exception {
        return new WorkbenchDocuments.Draft(base, GraphFixtures.load(Path.of("examples/modern/schema.json")), new WorkbenchDocuments.Editor(Map.of("person",
                new WorkbenchDocuments.Appearance(name, name, "#126e65", 120.0, 180.0, null, Map.of())), Map.of()));
    }

    String publish(WorkbenchDorisTest http, ServletWebServerApplicationContext server, long expected, long base, String name) throws Exception {
        String root = "/workbench/api/graphs/example/", id = UUID.randomUUID().toString();
        var saved = http.call(server, "PUT", root + "draft", json.writeValueAsString(Map.of("expectedRevision", expected, "content", draft(base, name))), true, 200);
        var intent = http.call(server, "POST", root + "publications/" + id + "/prepare", json.writeValueAsString(Map.of("draftRevision", saved.get("revision").asLong())), true, 200);
        String model = intent.get("modelRevision").asText();
        var report = http.call(server, "POST", root + "publications/" + id + "/review", json.writeValueAsString(Map.of("modelRevision", model)), true, 200);
        assertTrue(report.at("/report/canCommit").asBoolean(), report.toString());
        http.call(server, "POST", root + "publications/" + id, json.writeValueAsString(Map.of("modelRevision", model, "reviewDigest", report.get("digest").asText(), "acknowledgeImpact", true)), true, 200);
        return model;
    }

    @Test
    void historyComparison_keepsBothFrozenModelsAndWorksWithoutCurrentSourceTables() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                String schema = GraphFixtures.read(Path.of("examples/modern/schema.json")), path = "/workbench/api/graphs/example/versions/comparison";
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", schema, true, 200);
                String second = publish(http, server, 0, 1, "版本二");
                String third = publish(http, server, 1, 2, "版本三");
                var result = http.call(server, "GET", path + "?fromVersion=2&toVersion=3", "", true, 200);
                assertEquals(second, result.get("beforeModelRevision").asText());
                assertEquals(third, result.get("afterModelRevision").asText());
                assertTrue(result.get("changes").toString().contains("版本二"));
                assertTrue(result.get("changes").toString().contains("版本三"));
                http.call(server, "PUT", "/workbench/api/graphs/example/draft", json.writeValueAsString(Map.of("expectedRevision", 2, "content", draft(3, "未发布草稿"))), true, 200);
                assertEquals(result, http.call(server, "GET", path + "?fromVersion=2&toVersion=3", "", true, 200));
                assertFalse(result.toString().contains("未发布草稿"));
                var legacy = http.call(server, "GET", path + "?fromVersion=1&toVersion=2", "", true, 200);
                assertTrue(legacy.get("beforeModelRevision").isNull());
                var changed = (ObjectNode) json.readTree(schema);
                ((ObjectNode) changed.at("/vertices/person/properties")).put("name", "person_id");
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=3", changed.toString(), true, 200);
                var mapping = http.call(server, "GET", path + "?fromVersion=3&toVersion=4", "", true, 200);
                assertTrue(mapping.toString().contains("schema.vertices.person.properties.name"));
                setup.execute("DROP TABLE people");
                assertEquals(result, http.call(server, "GET", path + "?fromVersion=2&toVersion=3", "", true, 200), "历史对照不依赖当前Doris表是否可用");
                assertTrue(http.call(server, "GET", path + "?fromVersion=3&toVersion=3", "", true, 200).get("changes").isEmpty());
                http.call(server, "GET", path + "?fromVersion=2&toVersion=3", "", false, 401);
                for (String value : List.of("0", "-1", "bad", "9223372036854775808"))
                    http.call(server, "GET", path + "?fromVersion=" + value + "&toVersion=3", "", true, 400);
                http.call(server, "GET", path + "?fromVersion=2&toVersion=5", "", true, 404);
                Path model = state.resolve(".workbench/models/example/" + second + ".json");
                byte[] original = Files.readAllBytes(model);
                Files.writeString(model, Files.readString(model).replace("版本二", "损坏"));
                http.call(server, "GET", path + "?fromVersion=2&toVersion=3", "", true, 500);
                Files.write(model, original);
                assertEquals(result, http.call(server, "GET", path + "?fromVersion=2&toVersion=3", "", true, 200));
                assertEquals(4, http.call(server, "GET", "/graphs/example/schema", "", true, 200).get("version").asLong());
                assertEquals(3, http.call(server, "GET", "/workbench/api/graphs/example/draft", "", true, 200).get("revision").asLong());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }
}
