package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.math.*;
import java.sql.SQLException;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import org.ontograph.executor.frontier.ShortestPath;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 复合键的身份、结构及编译边界；数据库语义另由真实 Doris 验证。
 */
public class CompositeKeyTest {
    public static Schema.Mapping vertex(String table) {
        return GraphFixtures.mapping(table, null, null, null, null, null,
                Map.of("site", "site", "localId", "local_id", "name", "name"), List.of("site", "local_id"), null, null);
    }

    public static Schema.Mapping edge(String table, String from, String to) {
        return GraphFixtures.mapping(table, null, from, to, null, null, Map.of("weight", "weight"),
                List.of("site", "local_id"), List.of("source_site", "source_id"), List.of("target_site", "target_id"));
    }

    static Schema schema() {
        return new Schema(Map.of("Person", vertex("people")), Map.of("R", edge("relations", "Person", "Person")));
    }

    @Test
    void identity_delimitersUnicodeAndNumericRepresentations_areUnambiguousAndExact() {
        var keys = List.of(List.of("a", "bc"), List.of("ab", "c"), List.of("", "a:;"), List.of("a:;", ""),
                List.of("图", "😀"), List.of("2", "1"), List.of("1:2", "3"));
        var identities = new HashSet<String>();
        for (var values : keys)
            assertTrue(identities.add(GraphValue.sourceId(new GraphKey.Tuple(new ArrayList<>(values)))));
        var exact = new GraphKey.Tuple(List.of("图", new BigInteger("9223372036854775808")));
        assertEquals("k1;2;3:图19:9223372036854775808", exact.identity());
        assertEquals(exact.identity(), new GraphKey.Tuple(List.of("图", "9223372036854775808")).identity(), "LARGEINT 的 JDBC 字符串与精确整数表示必须共享身份");
        assertEquals(new GraphKey.Tuple(List.of("x", new BigDecimal("1.00"))).identity(), new GraphKey.Tuple(List.of("x", 1L)).identity());
        assertNotEquals(GraphValue.elementId(false, "Person", exact), GraphValue.elementId(false, "Person", exact.identity()));
        assertEquals("v:Person:MQ", GraphValue.elementId(false, "Person", 1L));
    }

    @Test
    void read_partialNullAndWrongBindings_failWithoutLosingDiagnosticValues() throws Exception {
        assertNull(GraphKey.read(Arrays.asList(null, null), 0, 2, true));
        assertThrows(SQLException.class, () -> GraphKey.read(Arrays.asList("site", null), 0, 2, true));
        assertThrows(SQLException.class, () -> GraphKey.read(List.of("site", 1.5), 0, 2, false));
        assertThrows(SQLException.class, () -> GraphKey.parts("site", 2));
        var tuple = new GraphKey.Tuple(List.of("site", BigInteger.TEN));
        var params = new ArrayList<Object>();
        assertEquals("((a = ? AND b = ?))", KeySql.in(List.of("a", "b"), List.of(tuple), params));
        assertEquals(List.of("site", BigInteger.TEN), params);
        assertEquals(Arrays.asList("site", null), new ResultShape.DiagnosticKey(2).read(Arrays.asList("site", null), 0));
        assertThrows(IllegalArgumentException.class, () -> new GraphKey.Tuple(List.of(1)));
        var maximum = new GraphKey.Tuple(List.of("", 1, "图", 2L, new BigDecimal("3.00"), new BigInteger("9223372036854775808"), ":;", "end"));
        assertEquals(8, GraphKey.parts(maximum, 8).size());
        assertThrows(SQLException.class, () -> GraphKey.parts(maximum, 7));
        assertThrows(IllegalArgumentException.class, () -> new GraphKey.Tuple(Collections.nCopies(9, "x")));
        assertThrows(Query.ResultLimit.class, () -> new Query.ResultBudget().addRow(List.of(new GraphKey.Tuple(List.of("x".repeat(300000), "x".repeat(300000))))));
    }

    @Test
    void schema_arraysAreImmutableAndStrict_rejectsMixedFormsAndInvalidArity() throws Exception {
        var mapper = Schema.strictMapper(new ObjectMapper());
        String valid = mapper.writeValueAsString(schema());
        assertEquals(schema(), Schema.validate(mapper.readValue(valid, Schema.class)));
        for (String columns : List.of("[]", "[\"site\",null]", "[\"site\",\"SITE\"]", "[\"site\",\"bad-name\"]")) {
            String invalid = valid.replace("[\"site\",\"local_id\"]", columns);
            assertThrows(IllegalArgumentException.class, () -> Schema.validate(mapper.readValue(invalid, Schema.class)), invalid);
        }
        assertThrows(Exception.class, () -> mapper.readValue(valid.replace("[\"site\",\"local_id\"]", "[1,2]"), Schema.class));
        var legacy = GraphFixtures.mapping("people", "local_id", null, null, null, null, Map.of());
        assertThrows(IllegalArgumentException.class, () -> Schema.validate(new Schema(Map.of("Person", legacy), schema().edges())));
        var mixed = GraphFixtures.mapping("people", "local_id", null, null, null, null, Map.of(), List.of("site", "local_id"), null, null);
        assertThrows(IllegalArgumentException.class, () -> Schema.validate(new Schema(Map.of("Person", mixed), Map.of())));
        assertThrows(UnsupportedOperationException.class, () -> vertex("people").ids().clear());
        assertThrows(IllegalArgumentException.class, () -> Schema.validate(new Schema(Map.of("Person", vertex("people"), "Child", legacy), Map.of(), Map.of("Child", "Person"))));
    }

    @Test
    void compile_distinctAndSeeds_preservesEveryNativeKeyComponent() throws Exception {
        var count = Compiler.compile(schema(), "MATCH (a:Person) RETURN count(DISTINCT a)");
        assertTrue(count.sql().contains("COUNT(DISTINCT v0.`obj_0`,v0.`obj_1`)"), count.sql());
        var variable = (VariablePath) Compiler.compile(schema(), "MATCH p=(a:Person)-[:R*0..2]->(b) RETURN p", Map.of(), 500).execution();
        var seeds = variable.patterns().getFirst().seeds();
        assertEquals(List.of(new GraphKey.Tuple(List.of("s", BigInteger.TEN))), seeds.shape().read(List.of("s", BigInteger.TEN)));
        assertTrue(variable.result().sql().contains("m.node_0_0_1"));
        assertFalse(variable.result().sql().contains("CAST(a.`obj_"), "候选关联使用原生分量，不用身份字符串");
    }

    @Test
    void compile_shortestMultipleProperties_keepBindingOrderAndRejectDuplicates() {
        String text = "MATCH (a:Person {site:$s,localId:$a}), (b:Person {site:$s,localId:$b}), p=shortestPath((a)-[:R*]->(b)) RETURN p";
        var plan = (ShortestPath) Compiler.compile(schema(), text, Map.of("s", "图", "a", 1L, "b", 2L), 500).execution();
        assertEquals(List.of("图", 1L), plan.start().parameters());
        assertEquals(List.of("图", 2L), plan.finish().parameters());
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), text.replace("localId:$a", "site:$a"), Map.of("s", "s", "a", 1, "b", 2), 500));
    }

    @Test
    void compile_singleElementArray_keepsScalarIdentityAndResultContract() throws Exception {
        var mapping = GraphFixtures.mapping("people", null, null, null, null, null, Map.of(), List.of("local_id"), null, null);
        var schema = new Schema(Map.of("Person", mapping), Map.of());
        var plan = Compiler.compile(schema, "MATCH (a:Person) RETURN a");
        var vertex = (GraphValue.Vertex) plan.shape().read(List.of("Person", BigInteger.TEN)).getFirst();
        assertEquals("10", vertex.id());
        assertEquals(GraphValue.elementId(false, "Person", 10), vertex.elementId());
    }

    @Test
    void compile_keyWidthBeyondCandidateBudget_rejectsBeforeSqlExpansion() {
        var vertices = new LinkedHashMap<String, Schema.Mapping>();
        for (int i = 0; i < 130; i++)
            vertices.put("V" + i, GraphFixtures.mapping("people", null, null, null, null, null,
                    Map.of(), List.of("k0", "k1", "k2", "k3", "k4", "k5", "k6", "k7"), null, null));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Compiler.compile(new Schema(vertices, Map.of()),
                "MATCH p=(a)-[*0..1]->(b) RETURN count(p)", Map.of(), 500)).getMessage().contains("2048"));
    }
}
