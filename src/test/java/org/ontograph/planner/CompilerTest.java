package org.ontograph.planner;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import org.ontograph.executor.frontier.ShortestPath;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

class CompilerTest {
    @Test void compile_graphElements_validatesVariablesAndSeparatesNativeProjection() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        var compiled = Compiler.compile(schema, "MATCH p=(a:person)-[r:knows]->(b:person) RETURN a,r,p,b.age",
                java.util.Map.of(), 501);
        assertEquals(List.of("a", "r", "p", "b.age"), compiled.columns());
        var plan = assertInstanceOf(Compiler.Plan.class, compiled.execution());
        assertEquals(4, plan.shape().columns().size());
        assertInstanceOf(ResultShape.Element.class, plan.shape().columns().get(0));
        assertInstanceOf(ResultShape.Path.class, plan.shape().columns().get(2));
        assertFalse(plan.sql().contains("JSON_OBJECT"));
        for (String invalid : List.of("MATCH (n:person) RETURN missing",
                "MATCH n=(n:person) RETURN n", "MATCH p=(a:person)-[p:knows]->(b:person) RETURN p",
                "MATCH (n:person) RETURN n AS result ORDER BY result"))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, invalid));
    }

    @Test void bindsLiteralAndResolvesProperty() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        var plan = Compiler.compile(schema, "MATCH (x:person {name:'marko'}) RETURN x.age");
        assertEquals(List.of("marko"), plan.parameters());
        assertFalse(plan.sql().contains("marko"));
        assertTrue(plan.sql().contains("`full_name`"));
        assertTrue(plan.sql().contains(" = ?"));
    }

    @Test void bindsWhereValuesAfterPatternAndKeepsExistingNames() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        var plan = Compiler.compile(schema, "MATCH (where:person {name:'marko'})-[and:knows]->(p:person) "
                + "WHERE and.weight >= 0.75 AND p.name <> 'vadas' RETURN p.age");
        assertEquals(List.of("marko", new java.math.BigDecimal("0.75"), "vadas"), plan.parameters());
        assertFalse(plan.sql().contains("vadas"));
        assertTrue(plan.sql().contains("e0.`p_weight` >= ? AND v1.`p_name` <> ?"));
    }

    @Test void compile_orderAndLimit_usesDorisOrderingAndBounds() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        String query = "MATCH (n:person) RETURN n.age AS age ORDER BY toInteger(age) DESC LIMIT ";
        assertTrue(Compiler.compile(schema, query + "0").sql().endsWith(
                "ORDER BY TRY_CAST(v0.`p_age` AS BIGINT) DESC NULLS FIRST LIMIT 0"));
        assertTrue(Compiler.compile(schema, query + "9999999999999999999").sql()
                .endsWith("LIMIT " + Compiler.MAX_ROWS));
        for (String invalid : List.of("-1", "1.5"))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, query + invalid));
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema,
                "MATCH (a:person)<-[:knows]->(b:person) RETURN b.name"));
    }

    @Test void compile_shortestPath_bindsEndpointsAndValidatesReferences() throws Exception {
        var schema = Schema.load(Path.of("examples/ldbc/schema.json"));
        String query = "MATCH (a:Person {id:$start}), (b:Person {id:$finish}), "
                + "p = shortestPath((a)-[:KNOWS*]-(b)) "
                + "RETURN CASE p IS NULL WHEN true THEN -1 ELSE length(p) END AS distance";
        var arguments = java.util.Map.<String, Object>of("start", 8796093022357L, "finish", 8796093022390L);
        var compiled = Compiler.compile(schema, query, arguments, 501);
        var shortest = assertInstanceOf(ShortestPath.class, compiled.execution());
        assertEquals(List.of("distance"), compiled.columns());
        assertEquals(List.of(8796093022357L), shortest.start().parameters());
        assertEquals(List.of(8796093022390L), shortest.finish().parameters());
        assertTrue(shortest.start().sql().contains("= ?"));
        for (String invalid : List.of(query.replace("length(p)", "length(a)"),
                query.replace(":KNOWS", ":missing"), query.replace("$finish", "$missing")))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, invalid, arguments, 501));
    }

    @Test void rejectsUnknownPropertyAndTrailingTokens() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        for (String query : List.of("MATCH (x:person) RETURN x.typo",
                "MATCH (x:person) WHERE z.age > 18 RETURN x.name",
                "MATCH (x:person) WHERE x.typo = 1 RETURN x.name",
                "MATCH (x) RETURN count(x) @", "MATCH (x) RETURN count(x); MATCH (y) RETURN count(y)"))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, query));
    }

    @Test void compile_shortestLength_supportsDirectionAndUpperBound() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        String query = "MATCH (a:person {name:'marko'}), (b:person {name:'vadas'}), "
                + "p=shortestPath((a)-[:knows*..3]->(b)) RETURN length(p) AS distance";
        var compiled = Compiler.compile(schema, query, java.util.Map.of(), 501);
        var path = assertInstanceOf(ShortestPath.class, compiled.execution());
        assertEquals(ShortestPath.Direction.OUT, path.direction());
        assertEquals(3, path.maxHops());
        assertFalse(path.returnUnreachable());
        assertEquals(List.of("distance"), compiled.columns());
        var incoming = Compiler.compile(schema, query.replace("-[:knows*..3]->", "<-[:knows*]-"), java.util.Map.of(), 501);
        assertEquals(ShortestPath.Direction.IN, ((ShortestPath) incoming.execution()).direction());
        var noAlias = Compiler.compile(schema, query.replace(" AS distance", ""), java.util.Map.of(), 501);
        assertEquals(List.of("length(p)"), noAlias.columns());
        for (String invalid : List.of(query.replace("*..3", "*..-1"), query.replace("*..3", "*..1.5"),
                query.replace("*..3", "*..2147483648"), query.replace("length(p)", "length(a)"),
                query.replace("-[:knows", "<-[:knows")))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, invalid, java.util.Map.of(), 501));
    }
}
