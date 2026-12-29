package org.ontograph.exploration;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.GraphServerTest;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.Compiler;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.WorkbenchDorisTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实HTTP和Doris原生复合键定位；不依赖公开业务属性，不改变现有源表。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class ElementLookupDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();

    @Test
    void vertexLookup_hiddenCompositeKeysAndSubtype_preservesIdentityAndChecksVersion() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            setup.execute("CREATE TABLE people (site VARCHAR(32) NOT NULL,id LARGEINT NOT NULL,amount DECIMAL(20,4) NOT NULL,name VARCHAR(32)) DUPLICATE KEY(site,id,amount) DISTRIBUTED BY HASH(site,id) BUCKETS 1 PROPERTIES('replication_num'='1')");
            setup.execute("INSERT INTO people VALUES ('图:;😀',170141183460469231731687303715884105727,123.4500,'kept'),('',-170141183460469231731687303715884105728,0,'outside')");
            setup.execute("CREATE VIEW members AS SELECT * FROM people WHERE name='kept'");
            try (var db = java.sql.DriverManager.getConnection(url, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"))) {
                for (String number : List.of("170141183460469231731687303715884105727", "-170141183460469231731687303715884105728"))
                    assertEquals(1L, ((Number) Query.execute(db, new Compiler.Plan("SELECT count(*) FROM people WHERE id=?",
                            List.of(new java.math.BigInteger(number)))).getFirst().getFirst()).longValue());
                assertEquals(0L, ((Number) Query.execute(db, new Compiler.Plan("SELECT count(*) FROM people WHERE id=?",
                        List.of(new java.math.BigInteger("170141183460469231731687303715884105726")))).getFirst().getFirst()).longValue());
            }
            var mapping = GraphFixtures.mapping("people", null, null, null, null, null, Map.of("name", "name"), List.of("site", "id", "amount"), null, null);
            var child = GraphFixtures.mapping("members", null, null, null, null, null, Map.of("name", "name"), mapping.idColumns(), null, null);
            var schema = new Schema(Map.of("Person", mapping, "Child", child), Map.of(), Map.of("Child", "Person"));
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                String path = "/workbench/api/graphs/example/exploration/vertex";
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                var original = http.call(server, "POST", "/graphs/example/query", "{\"cypher\":\"MATCH (n:Person) WHERE n.name='kept' RETURN n\"}", true, 200).at("/rows/0/0");
                String id = original.get("elementId").asText();
                assertFalse(original.get("properties").has("site"));
                String body = json.writeValueAsString(Map.of("mappingVersion", 1, "elementId", id));
                http.call(server, "POST", path, body, false, 401);
                assertEquals(original, http.call(server, "POST", path, body, true, 200).at("/rows/0/0"));
                var subtype = http.call(server, "POST", path, json.writeValueAsString(Map.of("mappingVersion", 1, "elementId", id, "label", "Child")), true, 200).at("/rows/0/0");
                assertEquals(id, subtype.get("elementId").asText());
                assertEquals("[\"Child\",\"Person\"]", subtype.get("labels").toString());
                String outside = http.call(server, "POST", "/graphs/example/query", "{\"cypher\":\"MATCH (n:Person) WHERE n.name='outside' RETURN n\"}", true, 200).at("/rows/0/0/elementId").asText();
                assertEquals("ELEMENT_NOT_FOUND", http.call(server, "POST", path, json.writeValueAsString(Map.of("mappingVersion", 1, "elementId", outside, "label", "Child")), true, 404).get("code").asText());
                for (String invalid : List.of("null", "{}", body.replace("\"mappingVersion\":1", "\"mappingVersion\":\"1\""), body.replace(id, id + "="), body.substring(0, body.length() - 1) + ",\"unknown\":1}"))
                    http.call(server, "POST", path, invalid, true, 400);
                http.call(server, "POST", path, " ".repeat(1024 * 1024 + 1), true, 413);
                String missing = ElementLookup.scope("example") + GraphValue.elementId(false, "Person", new GraphKey.Tuple(List.of("missing", "1", "0")));
                http.call(server, "POST", path, json.writeValueAsString(Map.of("mappingVersion", 1, "elementId", missing)), true, 404);
                var cancel = new QueryCancellation();
                cancel.cancel();
                assertThrows(QueryCancellation.Cancelled.class, () -> server.getBean(GraphService.class).lookupVertex("example", 1, id, null, cancel));
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=1", json.writeValueAsString(schema), true, 200);
                assertEquals("VERSION_CONFLICT", http.call(server, "POST", path, body, true, 409).get("code").asText());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }
}
