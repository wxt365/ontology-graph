package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

class CompilerLanguageTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    @Test
    void predicate_booleanPrecedence_keepsPatternFiltersAndBindsValuesInOrder() throws Exception {
        var compiled = Compiler.compile(schema(), "MATCH (n:person {name:$name}) WHERE n.age=1 OR n.age=2 "
                + "AND NOT (n.name IN ['x',$name] OR n.age IS NULL) RETURN n.name", Map.of("name", "marko"), 501);
        var plan = (Compiler.Plan) compiled.execution();
        assertEquals(List.of("marko", new BigDecimal("1"), new BigDecimal("2"), "x", "marko"), plan.parameters());
        assertTrue(plan.sql().contains("WHERE v0.`p_name` = ? AND (v0.`p_age` = ? OR v0.`p_age` = ? AND NOT ("));
        assertFalse(plan.sql().contains("marko"));
    }

    @Test
    void membership_listParameterOrEmptyList_neverInterpolatesValues() throws Exception {
        String attack = "x' OR 1=1 --";
        var compiled = Compiler.compile(schema(), "MATCH (n:person) WHERE n.name IN $names RETURN n.name",
                Map.of("names", List.of("marko", attack)), 501);
        var plan = (Compiler.Plan) compiled.execution();
        assertEquals(List.of("marko", attack), plan.parameters());
        assertTrue(plan.sql().contains("IN (?,?)"));
        assertFalse(plan.sql().contains(attack));
        assertTrue(Compiler.compile(schema(), "MATCH (n:person) WHERE NOT n.age IN [] RETURN n.name").sql().contains("NOT (1 = 0)"));
    }

    @Test
    void membership_invalidShapesAndExpansion_rejectBeforeExecution() throws Exception {
        String query = "MATCH (n:person) WHERE n.name IN $names RETURN n.name";
        for (Object invalid : Arrays.asList("marko", List.of(List.of("marko")), Arrays.asList("marko", null),
                List.of(true), List.of(Double.NaN), Collections.nCopies(1001, "x")))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), query, Map.of("names", invalid), 501));
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(),
                "MATCH (n:person {name:$names}) RETURN n.name", Map.of("names", List.of("marko")), 501));
        String expanded = "MATCH (n:person) WHERE " + String.join(" OR ", Collections.nCopies(5, "n.name IN $names")) + " RETURN n.name";
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), expanded, Map.of("names", Collections.nCopies(1000, "x")), 501));
    }

    @Test
    void aggregation_supportsPropertyDistinctAndAllRows_withoutLosingEmptySumContract() throws Exception {
        var plan = Compiler.compile(schema(), "MATCH (n:person) RETURN count(*),count(n.age),count(DISTINCT n.age),"
                + "avg(n.age),min(n.age),max(n.age),sum(DISTINCT n.age)");
        for (String function : List.of("COUNT(*)", "COUNT(v0.`p_age`)", "COUNT(DISTINCT v0.`p_age`)",
                "AVG(v0.`p_age`)", "MIN(v0.`p_age`)", "MAX(v0.`p_age`)", "COALESCE(SUM(DISTINCT v0.`p_age`), 0)"))
            assertTrue(plan.sql().contains(function), function);
        for (String invalid : List.of("avg(n)", "sum(*)", "count(DISTINCT *)"))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), "MATCH (n:person) RETURN " + invalid));
    }

    @Test
    void distinct_skipAndLimit_applyAfterOrderingAndRejectAmbiguousSort() throws Exception {
        var plan = Compiler.compile(schema(), "MATCH (n:person) RETURN DISTINCT n.age AS age ORDER BY toInteger(age) DESC SKIP 2 LIMIT 3");
        assertTrue(plan.sql().startsWith("SELECT DISTINCT "));
        assertTrue(plan.sql().endsWith("ORDER BY TRY_CAST(v0.`p_age` AS BIGINT) DESC NULLS FIRST LIMIT 3 OFFSET 2"));
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(),
                "MATCH (n:person) RETURN DISTINCT n.name ORDER BY n.age"));
        for (String skip : List.of("-1", "1.5", "9223372036854775808", "9223372036854775807"))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), "MATCH (n:person) RETURN n.name SKIP " + skip + " LIMIT 1"));
    }

    @Test
    void predicate_nestingAndRepeatedNot_areBoundedWithoutStackOverflow() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(),
                "MATCH (n:person) WHERE " + "(".repeat(33) + "n.age IS NULL" + ")".repeat(33) + " RETURN n.name"));
        assertDoesNotThrow(() -> Compiler.compile(schema(), "MATCH (n:person) WHERE " + "NOT ".repeat(4000) + "n.age IS NULL RETURN n.name"));
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), "MATCH (n:person) WHERE " + "NOT ".repeat(8200) + "n.age IS NULL RETURN n.name"));
    }

    @Test
    void names_keywordLabelsPropertiesAndVariables_keepContextAndParameterBinding() {
        String attack = "x' OR 1=1 --";
        for (String keyword : List.of("MATCH", "RETURN", "Order", "BY", "DISTINCT", "COUNT", "SUM", "AVG", "MIN", "MAX")) {
            var mapping = GraphFixtures.mapping("orders", "id", null, null, null, null, Map.of(keyword, "id"));
            var plan = (Compiler.Plan) Compiler.compile(new Schema(Map.of(keyword, mapping), Map.of()),
                    "MATCH (n:" + keyword + ") WHERE n." + keyword + "=$value RETURN n." + keyword, Map.of("value", attack), 501).execution();
            assertEquals(List.of(attack), plan.parameters(), keyword);
            assertFalse(plan.sql().contains(attack));
        }
        var mapping = GraphFixtures.mapping("orders", "id", null, null, null, null, Map.of("id", "id"));
        var schema = new Schema(Map.of("Order", mapping), Map.of());
        assertDoesNotThrow(() -> Compiler.compile(schema, "MATCH (RETURN:Order) RETURN RETURN"));
        assertDoesNotThrow(() -> Compiler.compile(schema, "MATCH (n:Order) RETURN n.id AS ORDER ORDER BY ORDER"));
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, "MATCH (n:Order) RETURN n; DROP TABLE orders"));
    }

    @Test
    void compile_scanProjectionMatrixKeepsItsExpansionBudget() {
        var vertices = new LinkedHashMap<String, Schema.Mapping>();
        for (int index = 0; index < 256; index++)
            vertices.put("V" + index,
                    GraphFixtures.mapping("people", "id", null, null, null, null, Map.of()));
        String cypher = "MATCH (n) RETURN count(DISTINCT n),count(DISTINCT n)";
        // 相同聚合复用原生键：256×(3+256)不再因为重复表达式越过展开预算。
        assertDoesNotThrow(() -> Compiler.compile(new Schema(vertices, Map.of()), cypher));
        // 独立标签增至361个时，361×(3+361)仍必须被原有预算拒绝。
        for (int index = 256; index < 361; index++)
            vertices.put("V" + index, GraphFixtures.mapping("people", "id", null, null, null, null, Map.of()));
        var error = assertThrows(IllegalArgumentException.class,
                () -> Compiler.compile(new Schema(vertices, Map.of()), cypher));
        assertTrue(error.getMessage().contains("131072"));
    }
}
