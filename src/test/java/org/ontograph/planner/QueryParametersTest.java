package org.ontograph.planner;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.ontograph.metadata.Schema;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.frontier.ShortestPathLimits;

import static org.junit.jupiter.api.Assertions.*;

/** 经真实编译入口验证参数诊断，错误信息不回显业务参数值。 */
class QueryParametersTest {
    @Test void validate_mutatedInputs_cannotChangeAcceptedSnapshot() {
        var list = new java.util.ArrayList<Object>(List.of("safe"));
        var input = new java.util.LinkedHashMap<String, Object>();
        input.put("names", list);
        var accepted = QueryParameters.validate(input, 1);
        list.add(true);
        input.put("names", List.of(List.of("nested")));
        input.clear();
        assertEquals(List.of("safe"), accepted.get("names"));
        assertThrows(UnsupportedOperationException.class, () -> ((List<?>) accepted.get("names")).clear());
        assertThrows(IllegalArgumentException.class, () -> accepted.get("later"));
    }

    @Test void compile_configuredListBudget_isSharedByParametersLiteralsAndAnalysis() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        String query = "MATCH (n:person) WHERE n.name IN $names RETURN n.name";
        var large = Map.<String, Object>of("names", Collections.nCopies(1500, "name"));
        assertEquals(1500, assertInstanceOf(Compiler.Plan.class,
                Compiler.compile(schema, query, large, 10, TraversalLimits.DEFAULT,
                        ShortestPathLimits.DEFAULT, 2000).execution()).parameters().size());
        assertEquals(1500, assertInstanceOf(Compiler.Plan.class,
                Compiler.analyze(schema, query, large, 10, TraversalLimits.DEFAULT,
                        ShortestPathLimits.DEFAULT, 2000).query().execution()).parameters().size());
        assertEquals("IN 列表最多允许 1000 个值", assertThrows(IllegalArgumentException.class,
                () -> Compiler.compile(schema, query, large, 10)).getMessage());
        for (String text : List.of(query, "MATCH (n:person) WHERE n.name IN ['a','b','c'] RETURN n.name")) {
            var error = assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, text,
                    text.equals(query) ? Map.of("names", List.of("a", "b", "c")) : Map.of(), 10,
                    TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, 2));
            assertEquals("IN 列表最多允许 2 个值", error.getMessage());
        }
        String inline = "MATCH (n:person) WHERE n.name IN ["
                + String.join(",", Collections.nCopies(1500, "'name'")) + "] RETURN n.name";
        assertEquals(1500, assertInstanceOf(Compiler.Plan.class, Compiler.compile(schema, inline, Map.of(), 10,
                TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, 2000).execution()).parameters().size());
        var all = Map.<String, Object>of("names", Collections.nCopies(4096, "name"));
        assertEquals(4096, assertInstanceOf(Compiler.Plan.class, Compiler.compile(schema, query, all, 10,
                TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, 4096).execution()).parameters().size());
        assertEquals("查询绑定值最多允许 4096 个", assertThrows(IllegalArgumentException.class,
                () -> Compiler.compile(schema, "MATCH (n:person {name:'x'}) WHERE n.name IN $names RETURN n.name",
                        all, 10, TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, 4096)).getMessage());
    }

    @Test void compile_missingParameter_reportsNameAcrossSqlFrontierAndShortestPath() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        for (String cypher : List.of(
                "MATCH (n:person {name:$missing}) RETURN n.name",
                "MATCH (n:person) WHERE n.age=$missing RETURN n.name",
                "MATCH (n:person) WHERE n.name IN $missing RETURN n.name",
                "MATCH (n:person) WHERE n.name IN [$missing] RETURN n.name",
                "MATCH (a:person {name:$missing})-[:knows*0..1]->(b) RETURN b.name",
                "MATCH (a:person)-[:knows*0..1 {weight:$missing}]->(b) RETURN b.name",
                "MATCH (a:person {name:$missing}), (b:person {name:'b'}), "
                        + "p=shortestPath((a)-[:knows*]-(b)) RETURN length(p)",
                "MATCH (a:person {name:'a'}), (b:person {name:'b'}), "
                        + "p=shortestPath((a)-[:knows* {weight:$missing}]-(b)) RETURN length(p)")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> Compiler.compile(schema, cypher, Map.of("other", "private-value"), 10), cypher);
            assertEquals("缺少参数 $missing", error.getMessage(), cypher);
        }
    }

    @Test void validate_invalidPresentValues_keepTypeErrorsRatherThanMissingParameter() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        String cypher = "MATCH (n:person) WHERE n.name IN $names RETURN n.name";
        var wrongType = assertThrows(IllegalArgumentException.class,
                () -> Compiler.compile(schema, cypher, Map.of("names", "private-value"), 10));
        assertEquals("IN 参数必须是一维数值/字符串列表", wrongType.getMessage());
        for (Object value : Arrays.asList(null, true, Double.NaN, List.of(List.of("private-value")))) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> Compiler.compile(schema, cypher, Collections.singletonMap("names", value), 10));
            assertTrue(error.getMessage().startsWith("parameters.names"));
            assertFalse(error.getMessage().contains("private-value"));
        }
    }

    @Test void validate_parameterNamesAndExactNumbers_keepOriginalRules() {
        var integer = new BigInteger("170141183460469231731687303715884105727");
        var decimal = new BigDecimal("0.123456789012345678901234567890");
        var parameters = QueryParameters.validate(Map.of("Value_1", integer, "_value", decimal));
        assertSame(integer, parameters.get("Value_1"));
        assertSame(decimal, parameters.get("_value"));
        var exactList = (List<?>) QueryParameters.validate(Map.of("numbers", List.of(integer, decimal))).get("numbers");
        assertSame(integer, exactList.get(0));
        assertSame(decimal, exactList.get(1));
        assertEquals("缺少参数 $value_1", assertThrows(IllegalArgumentException.class,
                () -> parameters.get("value_1")).getMessage());
        for (String key : Arrays.asList(null, "", "$name", "1name", "bad-name", "中文")) {
            assertEquals("parameters 的键必须是省略美元符号的合法参数名",
                    assertThrows(IllegalArgumentException.class,
                            () -> QueryParameters.validate(Collections.singletonMap(key, "private-value")))
                            .getMessage());
        }
    }

    @Test void compile_listAndExpandedBindingBudgets_keepExistingBoundaries() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        String query = "MATCH (n:person) WHERE n.name IN $names RETURN n.name";
        var parameters = Map.<String, Object>of("names", Collections.nCopies(1000, "private-value"));
        assertEquals(1000, assertInstanceOf(Compiler.Plan.class,
                Compiler.compile(schema, query, parameters, 10).execution()).parameters().size());
        assertEquals("IN 列表最多允许 1000 个值", assertThrows(IllegalArgumentException.class,
                () -> Compiler.compile(schema, query,
                        Map.of("names", Collections.nCopies(1001, "private-value")), 10)).getMessage());
        String predicate = String.join(" OR ", Collections.nCopies(4, "n.name IN $names"));
        var atLimit = assertInstanceOf(Compiler.Plan.class, Compiler.compile(schema,
                "MATCH (n:person) WHERE " + predicate + " OR n.name IN $tail RETURN n.name",
                Map.of("names", parameters.get("names"), "tail", Collections.nCopies(96, "tail")), 10)
                .execution());
        assertEquals(4096, atLimit.parameters().size());
        assertEquals("查询绑定值最多允许 4096 个", assertThrows(IllegalArgumentException.class,
                () -> Compiler.compile(schema,
                        "MATCH (n:person) WHERE " + predicate + " OR n.name IN $tail RETURN n.name",
                        Map.of("names", parameters.get("names"), "tail", Collections.nCopies(97, "tail")), 10))
                        .getMessage());
    }
}
