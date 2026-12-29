package org.ontograph.executor.sql;

import org.ontograph.GraphFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DorisLayoutTest {
    private static final String CYPHER =
            "MATCH (:V)-[:E]->(:V)-[r:E]->(:V) RETURN count(r)";

    private record Scenario(String name, String cypher, long expected) {
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DORIS_LAYOUT_TEST_URL", matches = ".+")
    void compareTwoHopLayouts() throws Exception {
        compare(false, List.of(new Scenario("full", CYPHER, 640000)));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DORIS_LAYOUT_TEST_URL", matches = ".+")
    void compareSeededTwoHopLayouts() throws Exception {
        String query = "MATCH (:V {id:%d})-[:E]->(:V)-[r:E]->(:V) RETURN count(r)";
        compare(true, List.of(new Scenario("ordinary", query.formatted(5000), 64),
                new Scenario("hub", query.formatted(0), 32000)));
    }

    private static void compare(boolean skewed, List<Scenario> scenarios) throws Exception {
        String database = "graph_layout_" + UUID.randomUUID().toString().replace("-", "");
        Path output = Files.createDirectories(Path.of("target", "layout", database));
        try (Connection db = DriverManager.getConnection(System.getenv("DORIS_LAYOUT_TEST_URL"),
                System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
             Statement sql = db.createStatement()) {
            sql.execute("CREATE DATABASE " + database);
            try (var fixture = GraphFixtures.use(database)) {
                sql.execute("USE " + database);
                var baseline = prepare(sql, "by_edge", false, skewed);
                var colocated = prepare(sql, "by_source", true, skewed);
                sql.execute("SET enable_profile=true");
                sql.execute("SET enable_sql_cache=false");
                for (Scenario scenario : scenarios) {
                    Path dir = scenarios.size() == 1 ? output : Files.createDirectory(output.resolve(scenario.name()));
                    measure(db, sql, scenario, Compiler.compile(baseline, scenario.cypher()),
                            Compiler.compile(colocated, scenario.cypher()), dir);
                }
            } finally {
                sql.execute("DROP DATABASE " + database);
            }
        }
    }

    private static void measure(Connection db, Statement sql, Scenario scenario, Compiler.Plan baseline,
                                Compiler.Plan colocated, Path output) throws Exception {
        var expected = List.of(List.of(scenario.expected()));
        for (var plan : List.of(baseline, colocated)) {
            try (var explain = db.prepareStatement("EXPLAIN " + plan.sql())) {
                for (int i = 0; i < plan.parameters().size(); i++)
                    explain.setObject(i + 1, plan.parameters().get(i));
                try (var rows = explain.executeQuery()) {
                    var lines = new StringBuilder();
                    while (rows.next()) lines.append(rows.getString(1)).append('\n');
                    Files.writeString(output.resolve(plan == baseline ? "by_edge.plan" : "by_source.plan"), lines);
                }
            }
            assertEquals(expected, Query.execute(db, plan));
        }
        try (var measurements = Files.newBufferedWriter(output.resolve("runs.tsv"))) {
            measurements.write("round\tlayout\tclient_ms\tquery_id\n");
            for (int round = 0; round < 8; round++) {
                // 每一轮交换执行顺序，避免布局与固定顺序相关。
                var order = round % 2 == 0 ? List.of(baseline, colocated) : List.of(colocated, baseline);
                for (var plan : order) {
                    long start = System.nanoTime();
                    var rows = Query.execute(db, plan);
                    double millis = (System.nanoTime() - start) / 1e6;
                    assertEquals(expected, rows);
                    try (var id = sql.executeQuery("SELECT LAST_QUERY_ID()")) {
                        id.next();
                        String layout = plan == baseline ? "by_edge" : "by_source";
                        measurements.write((round + 1) + "\t" + layout + "\t" + millis + "\t" + id.getString(1) + "\n");
                    }
                }
            }
        }
    }

    static Schema prepare(Statement sql, String suffix, boolean colocate, boolean skewed) throws Exception {
        String vertices = "vertices_" + suffix;
        String edges = "edges_" + suffix;
        String properties = colocate ? ",'colocate_with'='source_group'" : "";
        String buckets = ") BUCKETS 8 PROPERTIES ('replication_num'='1'" + properties + ")";
        sql.execute("CREATE TABLE " + vertices + " (id BIGINT NOT NULL) DUPLICATE KEY(id)"
                + " DISTRIBUTED BY HASH(id" + buckets);
        sql.execute("CREATE TABLE " + edges + " (id BIGINT NOT NULL, src BIGINT NOT NULL, dst BIGINT NOT NULL)"
                + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(" + (colocate ? "src" : "id") + buckets);
        sql.execute("INSERT INTO " + vertices + " SELECT number FROM numbers('number'='10000')");
        sql.execute("INSERT INTO " + edges + " SELECT number, number DIV 8,"
                + " (number DIV 8 + 1 + number % 8) % 10000 FROM numbers('number'='80000')");
        if (skewed)
            sql.execute("INSERT INTO " + edges + " SELECT 80000 + number, 0, 9 + number"
                    + " FROM numbers('number'='3992')");
        for (String table : List.of(vertices, edges))
            sql.execute("ANALYZE TABLE " + table + " WITH SYNC");
        var vertex = GraphFixtures.mapping(vertices, "id", null, null, null, null, Map.of("id", "id"));
        var edge = GraphFixtures.mapping(edges, "id", "V", "V", "src", "dst", Map.of());
        return new Schema(Map.of("V", vertex), Map.of("E", edge));
    }
}
