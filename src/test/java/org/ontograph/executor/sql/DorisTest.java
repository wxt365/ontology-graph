package org.ontograph.executor.sql;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.sql.DriverManager;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DorisTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
    void matchesPuppyGraphBaseline() throws Exception {
        String name = "graph_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(System.getenv("DORIS_TEST_URL"),
                System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
             var setup = db.createStatement()) {
            setup.execute("CREATE DATABASE " + name);
            try (var fixture = GraphFixtures.use(name)) {
                var schema = GraphFixtures.load(Path.of("examples/modern/schema.json"));
                setup.execute("USE " + name);
                for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                    if (!sql.isBlank()) setup.execute(sql);
                check(db, schema, "MATCH (n) RETURN count(n)", List.of(List.of(6L)));
                check(db, schema, "MATCH ()-[r]->() RETURN count(r)", List.of(List.of(6L)));
                check(db, schema, "MATCH (:person {name:'marko'})-[r:knows]->(b:person) RETURN b.name, r.weight ORDER BY b.name",
                        List.of(List.of("josh", 1.0), List.of("vadas", 0.5)));
                check(db, schema, "MATCH (:person {name:'marko'})-[:knows]->(b:person)-[:created]->(s:software) RETURN b.name, s.name ORDER BY s.name",
                        List.of(List.of("josh", "lop"), List.of("josh", "ripple")));
                setup.execute("INSERT INTO knows VALUES ('e13','v1','v4',0.75)");
                check(db, schema, "MATCH (:person {name:'marko'})-[r:knows]->(b:person {name:'josh'}) RETURN count(r), count(DISTINCT b), sum(r.weight)",
                        List.of(List.of(2L, 1L, 1.75)));
                var filtered = Compiler.compile(schema, "MATCH (:person {name:'marko'})-[r:knows]->(p:person) "
                        + "WHERE p.age >= 30 AND r.weight < 1 RETURN p.name, r.weight");
                assertEquals(List.of(List.of("josh", 0.75)), Query.execute(db, filtered));
                var explain = new Compiler.Plan("EXPLAIN " + filtered.sql(), filtered.parameters());
                var predicates = Query.execute(db, explain).stream().map(row -> row.get(0).toString())
                        .filter(line -> line.contains("PREDICATES:")).toList();
                for (String column : List.of("full_name", "age", "weight"))
                    assertTrue(predicates.stream().anyMatch(line -> line.contains(column)), predicates.toString());
                var distinct = Compiler.compile(schema, "MATCH (p:person) RETURN count(DISTINCT p)");
                assertEquals(List.of(List.of(4L)), Query.execute(db, distinct));
                try (var rows = setup.executeQuery("EXPLAIN " + distinct.sql())) {
                    var physicalPlan = new StringBuilder();
                    while (rows.next()) physicalPlan.append(rows.getString(1)).append('\n');
                    assertTrue(physicalPlan.toString().toLowerCase(Locale.ROOT).contains("multi_distinct_count("),
                            physicalPlan.toString());
                }
                // 同一个 ID 在两个标签下表示两个点。
                setup.execute("INSERT INTO software VALUES ('v1','shared-id','java')");
                check(db, schema, "MATCH (n) RETURN count(DISTINCT n)", List.of(List.of(7L)));
                setup.execute("INSERT INTO knows VALUES ('loop','v1','v1',1.0)");
                check(db, schema, "MATCH (:person {name:'marko'})-[r:knows]-(:person {name:'marko'}) RETURN count(r)",
                        List.of(List.of(1L)));
                check(db, schema, "MATCH (:person {name:'marko'})-[:knows]-(b:person)-[r:knows]-(:person {name:'marko'}) RETURN count(r)",
                        List.of(List.of(2L)));
                // 单键无向等值连接仍保留平行边、入向匹配和自环只出现一次的语义。
                check(db, schema, "MATCH (:person)-[r:knows]-(:person) RETURN count(r)",
                        List.of(List.of(7L)));
                check(db, schema, "MATCH (:person {name:'vadas'})-[r:knows]-(b) RETURN b.name,r.weight",
                        List.of(List.of("marko", 0.5)));
                // software中已有相同物理ID，不能被无标签端点连接混入person身份域。
                check(db, schema, "MATCH p=(:person {name:'marko'})-[:knows]-(b) RETURN count(DISTINCT p)",
                        List.of(List.of(4L)));
            } finally {
                setup.execute("DROP DATABASE " + name);
            }
        }
    }

    private static void check(java.sql.Connection db, Schema schema, String query, List<List<Object>> expected)
            throws Exception {
        assertEquals(expected, Query.execute(db, Compiler.compile(schema, query)), query);
    }
}
