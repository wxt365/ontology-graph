package org.ontograph.executor.sql;

import org.ontograph.GraphFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DorisTwoStageTest {
    private static final int BATCH_SIZE = 1000;
    private static final String FIRST = """
            SELECT e.dst, COUNT(*), SUM(IF(e.src=e.dst, 1, 0))
            FROM vertices_by_source start_v
            JOIN edges_by_source e ON start_v.id=e.src
            JOIN vertices_by_source mid ON e.dst=mid.id
            WHERE start_v.id=? GROUP BY e.dst ORDER BY e.dst
            """;
    private static final String SECOND = """
            SELECT e.src, COUNT(*) FROM edges_by_source e
            JOIN vertices_by_source end_v ON end_v.id=e.dst
            WHERE e.src IN (%s) GROUP BY e.src
            """;

    @Test
    @EnabledIfEnvironmentVariable(named = "DORIS_LAYOUT_TEST_URL", matches = ".+")
    void compareStrategies() throws Exception {
        String database = "graph_stages_" + UUID.randomUUID().toString().replace("-", "");
        Path output = Files.createDirectories(Path.of("target", "layout", database));
        try (var db = DriverManager.getConnection(System.getenv("DORIS_LAYOUT_TEST_URL"),
                System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD")); var setup = db.createStatement()) {
            setup.execute("CREATE DATABASE " + database);
            try (var fixture = GraphFixtures.use(database)) {
                setup.execute("USE " + database);
                var schema = DorisLayoutTest.prepare(setup, "by_source", true, true);
                setup.execute("SET enable_sql_cache=false");
                setup.execute("SET enable_profile=true");
                try (var samples = Files.newBufferedWriter(output.resolve("runs.tsv"))) {
                    samples.write("seed\tround\tstrategy\tpaths\tclient_ms\n");
                    for (long seed : List.of(5000L, 0L)) {
                        long expected = seed == 0 ? 32000 : 64;
                        var single = compile(schema, seed);
                        var explainDir = Files.createDirectory(output.resolve("seed-" + seed));
                        assertEquals(expected, number(run(db, single, explainDir, "single").get(0).get(0)));
                        assertEquals(expected, staged(db, seed, explainDir));
                        for (int round = 1; round <= 8; round++) {
                            for (int position = 0; position < 2; position++) {
                                boolean split = (round + position) % 2 == 0;
                                long start = System.nanoTime();
                                long paths = split ? staged(db, seed, null)
                                        : number(Query.execute(db, single).get(0).get(0));
                                double millis = (System.nanoTime() - start) / 1e6;
                                assertEquals(expected, paths);
                                samples.write(seed + "\t" + round + "\t" + (split ? "staged" : "single")
                                        + "\t" + paths + "\t" + millis + "\n");
                            }
                        }
                    }
                }
                // 增加一条自环和一条平行边，核对首跳多重性及同边不可复用。
                setup.execute("INSERT INTO edges_by_source VALUES (90000,5000,5000),(90001,5000,5001)");
                assertEquals(81L, staged(db, 5000, null));
                assertEquals(81L, number(Query.execute(db, compile(schema, 5000)).get(0).get(0)));
            } finally {
                setup.execute("DROP DATABASE " + database);
            }
        }
    }

    private static Compiler.Plan compile(Schema schema, long seed) {
        return Compiler.compile(schema, "MATCH (:V {id:" + seed + "})-[:E]->(:V)-[r:E]->(:V) RETURN count(r)");
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    private static long staged(Connection db, long seed, Path diagnostics) throws Exception {
        var frontier = run(db, new Compiler.Plan(FIRST, List.of(seed)), diagnostics, "first");
        long paths = 0;
        for (int offset = 0; offset < frontier.size(); offset += BATCH_SIZE) {
            var batch = frontier.subList(offset, Math.min(offset + BATCH_SIZE, frontier.size()));
            var ids = batch.stream().map(row -> row.get(0)).toList();
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
            var plan = new Compiler.Plan(SECOND.formatted(placeholders), ids);
            Map<Long, Long> degrees = new HashMap<>();
            for (var row : run(db, plan, diagnostics, "second-" + (offset / BATCH_SIZE + 1)))
                degrees.put(number(row.get(0)), number(row.get(1)));
            for (var row : batch) {
                long degree = degrees.getOrDefault(number(row.get(0)), 0L);
                paths += number(row.get(1)) * degree - number(row.get(2));
            }
        }
        return paths;
    }

    private static List<List<Object>> run(Connection db, Compiler.Plan plan, Path diagnostics,
                                          String stage) throws Exception {
        var rows = Query.execute(db, plan);
        if (diagnostics != null) {
            try (var stmt = db.createStatement(); var id = stmt.executeQuery("SELECT LAST_QUERY_ID()")) {
                id.next();
                Files.writeString(diagnostics.resolve(stage + ".id"), id.getString(1));
            }
            var explain = new Compiler.Plan("EXPLAIN " + plan.sql(), plan.parameters());
            var lines = Query.execute(db, explain).stream().map(row -> row.get(0).toString()).toList();
            Files.write(diagnostics.resolve(stage + ".plan"), lines);
        }
        return rows;
    }
}
