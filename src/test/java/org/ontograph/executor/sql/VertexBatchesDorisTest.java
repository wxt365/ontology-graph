package org.ontograph.executor.sql;

import org.ontograph.GraphFixtures;
import java.sql.Connection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.ontograph.GraphServerTest;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class VertexBatchesDorisTest {
    private static final String LAYOUT = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
    private final VertexBatches batches = new VertexBatches();
    private List<List<Object>> read(Connection db, String cypher, long version, int physicalRows) throws Exception {
        var schema = new Schema(
            Map.of("P", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of("name", "name"))),
            Map.of("R", GraphFixtures.mapping("links", "id", "P", "P", "src", "dst", Map.of())));
        var query = Compiler.compile(schema, cypher, Map.of(), Compiler.MAX_ROWS);
        var cancellation = new QueryCancellation();
        cancellation.enableDiagnostics();
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new QueryMetrics(registry, 0);
            var observation = metrics.observe(version, cypher);
            try (var attached = cancellation.observe(observation)) {
                var result = batches.execute(db, "people", version, query, cancellation,
                        Query.ExecutionLimits.DEFAULT, Compiler.MAX_ROWS);
                assertEquals(physicalRows, cancellation.summary().jdbcRows());
                assertEquals(1, cancellation.summary().sqlExecutions());
                return result;
            } finally {
                metrics.finish(observation, QueryMetrics.Outcome.SUCCESS, null, cypher);
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void execute_inventoryAndCounts_preserveNullsPartialBatchFreshnessAndVersionIsolation() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            var db = setup.getConnection();
            setup.execute("CREATE TABLE people (id BIGINT NOT NULL,name VARCHAR(64)) UNIQUE KEY(id)" + LAYOUT);
            setup.execute("CREATE TABLE links (id BIGINT NOT NULL,src BIGINT,dst BIGINT) UNIQUE KEY(id)" + LAYOUT);
            setup.execute("INSERT INTO people SELECT number,IF(number=0,NULL,CONCAT('人,;',CAST(number AS STRING))) "
                    + "FROM numbers('number'='4101')");
            setup.execute("INSERT INTO links SELECT number,number,0 FROM numbers('number'='4101')");
            for (String cypher : List.of("MATCH (p:P) RETURN DISTINCT p",
                    "MATCH (p:P)-[r:R]->(q:P) RETURN p,count(DISTINCT r),count(DISTINCT q)")) {
                var plain = read(db, cypher, 1, 4101);
                var packed = read(db, cypher, 1, 257);
                assertEquals(4101, packed.size());
                assertEquals(new HashSet<>(plain), new HashSet<>(packed));
                assertEquals(4101, read(db, cypher, 2, 4101).size());
            }
            setup.execute("INSERT INTO people VALUES (0,'新值'),(9223372036854775807,NULL)");
            var updated = read(db, "MATCH (p:P) RETURN DISTINCT p", 1, 257);
            assertEquals(4102, updated.size());
            var vertices = updated.stream().map(row -> (GraphValue.Vertex) row.getFirst()).toList();
            assertTrue(vertices.stream().anyMatch(v -> v.id().equals("0") && "新值".equals(v.properties().get("name"))));
            assertTrue(vertices.stream().anyMatch(v -> v.id().equals(Long.toString(Long.MAX_VALUE)) && v.properties().isEmpty()));
        });
    }
}
