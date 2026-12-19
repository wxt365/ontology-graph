package org.ontograph.workbench;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.GraphServerTest;
import org.ontograph.model.GraphValue;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;

/** 3B真实Doris小图验收：成本优先、平行边、不可达和全量负权校验。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class WeightedShortestPathDorisTest {
    @TempDir Path state;
    private final ObjectMapper json = new ObjectMapper();

    private static String id(String graph, long value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(graph.getBytes()) + "/"
                + GraphValue.elementId(false, "person", value);
    }

    @Test
    void dijkstra_prefersLowerCostPathAndRejectsNegativeEdgeAnywhere() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String layout = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE weighted_people (id BIGINT NOT NULL,name VARCHAR(32)) UNIQUE KEY(id)" + layout);
            setup.execute("CREATE TABLE weighted_edges (id BIGINT NOT NULL,src BIGINT NOT NULL,dst BIGINT NOT NULL,cost DECIMAL(10,2) NOT NULL) DUPLICATE KEY(id)" + layout);
            setup.execute("INSERT INTO weighted_people VALUES (1,'A'),(2,'B'),(3,'C'),(4,'D'),(5,'E')");
            setup.execute("INSERT INTO weighted_edges VALUES (1,1,3,10.00),(2,1,2,2.00),(3,2,3,3.00),(4,1,2,4.00)");
            var schema = new org.ontograph.metadata.Schema(
                    Map.of("person", new org.ontograph.metadata.Schema.Mapping("weighted_people", "id", null, null, null, null, Map.of("name", "name"))),
                    Map.of("links", new org.ontograph.metadata.Schema.Mapping("weighted_edges", "id", "person", "person", "src", "dst", Map.of("cost", "cost"))));
            var http = new WorkbenchDorisTest(); http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/weighted/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                var options = Map.of("mappingVersion", 1, "source", Map.of("elementId", id("weighted", 1L)),
                        "target", Map.of("elementId", id("weighted", 3L)), "relationshipType", "links",
                        "direction", "OUT", "weightProperty", "cost");
                JsonNode result = http.call(server, "POST", "/graphs/weighted/query",
                        json.writeValueAsString(Map.of("cypher", "CALL algo.weightedShortestPath($options)",
                                "parameters", Map.of("options", options))), true, 200);
                assertEquals(List.of("path", "totalCost", "found", "inputDigest", "inputConsistency"),
                        json.convertValue(result.get("columns"), java.util.List.class));
                assertEquals("5", result.at("/rows/0/1").asText());
                assertTrue(result.at("/rows/0/2").asBoolean());
                assertEquals(List.of("1", "2", "3"), result.at("/rows/0/0/vertices").findValuesAsText("id"));
                assertEquals("MATERIALIZED_OBSERVATION", result.at("/rows/0/4").asText());

                var unreachable = Map.of("mappingVersion", 1, "source", Map.of("elementId", id("weighted", 4L)),
                        "target", Map.of("elementId", id("weighted", 5L)), "relationshipType", "links",
                        "direction", "OUT", "weightProperty", "cost");
                var missing = http.call(server, "POST", "/graphs/weighted/query",
                        json.writeValueAsString(Map.of("cypher", "CALL algo.weightedShortestPath($options)",
                                "parameters", Map.of("options", unreachable))), true, 200);
                assertFalse(missing.at("/rows/0/2").asBoolean());
                assertTrue(missing.at("/rows/0/0").isNull());

            }
            try (var server = http.startWithBolt(url)) {
                var options = Map.of("mappingVersion", 1, "source", Map.of("elementId", id("weighted", 1L)),
                        "target", Map.of("elementId", id("weighted", 3L)), "relationshipType", "links",
                        "direction", "OUT", "weightProperty", "cost");
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(org.ontograph.bolt.BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("weighted"))) {
                    var result = session.run("CALL algo.weightedShortestPath($options)", Map.of("options", options));
                    assertEquals("5", result.single().get("totalCost").asString());
                }
            }
            setup.execute("INSERT INTO weighted_edges VALUES (5,4,5,-1.00)");
            try (var server = http.start(url)) {
                var options = Map.of("mappingVersion", 1, "source", Map.of("elementId", id("weighted", 1L)),
                        "target", Map.of("elementId", id("weighted", 3L)), "relationshipType", "links",
                        "direction", "OUT", "weightProperty", "cost");
                assertEquals("DORIS_ERROR", http.call(server, "POST", "/graphs/weighted/query",
                        json.writeValueAsString(Map.of("cypher", "CALL algo.weightedShortestPath($options)",
                                "parameters", Map.of("options", options))), true, 502).get("code").asText());
            }
        });
    }
}
