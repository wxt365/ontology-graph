package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherParser;
import org.ontograph.parser.CypherSyntax;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.planner.DorisScanSql.*;

/**
 * 绑定状态的身份索引、局部名称恢复及资产依赖边界，不依赖Doris返回结果。
 */
class QueryBindingsTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private CypherParser.QueryContext query(String cypher) {
        return CypherSyntax.parse(cypher).statement().query();
    }

    private CypherParser.PropContext prop(String name, String property) {
        return query("MATCH (" + name + ":person) RETURN " + name + "." + property).item(0).expr().prop();
    }

    private Scan node(QueryBindings bindings, String alias) throws Exception {
        var node = query("MATCH (a:person) RETURN a").matchClause(0).pattern(0).node(0);
        return bindings.bind(alias, node.var, node.label, schema().vertices(), false);
    }

    private Compiler.Analysis analyze(Schema schema, String cypher) {
        return Compiler.analyze(schema, cypher, Map.of(), 501, TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT);
    }

    @Test
    void stateViews_keepIdentityAfterProjectionMutationAndRejectExternalWrites() throws Exception {
        var bindings = new QueryBindings(true);
        var first = node(bindings, "v0");
        var repeated = node(bindings, "v1");
        var edge = query("MATCH (a)-[r:knows]->(b) RETURN r").matchClause(0).pattern(0).edge(0);
        var relation = bindings.bind("e0", edge.var, null, Map.of("knows", schema().edges().get("knows")), true);
        bindings.relationshipList(relation, 3);
        var variables = bindings.variables();
        var lists = bindings.relationshipLists();
        var order = bindings.order();
        repeated.property("age");
        relation.property("weight");
        nativeKeys(repeated, "person", List.of("person_id"));
        nativeKeys(relation, "knows", List.of("edge_id"));
        assertSame(first, bindings.prior(repeated));
        assertSame(first, variables.get("a"));
        assertEquals(3, lists.get(relation));
        assertEquals(List.of(first, repeated, relation), order);
        // 相同登记内容的另一个Scan仍有独立身份，不能命中原扫描的关联索引。
        var equal = new Scan(relation.alias(), relation.types(), relation.fields(), true, relation.nativeFields());
        assertNotEquals(relation, equal);
        assertNull(lists.get(equal));
        assertThrows(UnsupportedOperationException.class, variables::clear);
        assertThrows(UnsupportedOperationException.class, lists::clear);
        assertThrows(UnsupportedOperationException.class, order::clear);
    }

    @Test
    void localScope_shadowingAndFailedPropertyRestoreGlobalBinding() throws Exception {
        var bindings = new QueryBindings(true);
        var global = node(bindings, "v0");
        var local = new Scan("l0", Map.of("knows", schema().edges().get("knows")), new LinkedHashSet<>(), true, new LinkedHashMap<>());
        bindings.local("a", local);
        try {
            // 局部列表成员缺少属性仍是NULL投影，不能按全局a的属性规则提前拒绝。
            assertEquals("l0.`p_missing`", bindings.property(prop("a", "missing")));
            assertThrows(IllegalArgumentException.class, () -> bindings.property(prop("ghost", "age")));
        } finally {
            bindings.clearLocal();
        }
        assertEquals("v0.`p_age`", bindings.property(prop("a", "age")));
        assertEquals(Set.of("age"), global.fields());
        assertEquals(Set.of("missing"), local.fields());
        assertNull(bindings.localName());
        assertNull(bindings.localScan());
    }

    @Test
    void dependencies_includeEndpointsAndIdentityParentWithoutUnreferencedProperties() throws Exception {
        var identity = CompilerContractTest.schema("identity");
        var vertices = new LinkedHashMap<>(identity.vertices());
        vertices.put("Unused", GraphFixtures.mapping("unused", "id", null, null, null, null, Map.of("secret", "secret")));
        var schema = new Schema(vertices, identity.edges(), identity.identityLabels());
        var analysis = analyze(schema, "MATCH (a:Child)-[r:R]->(b:Child) RETURN a.extra,count(r)");
        var dependencies = analysis.bindings();
        assertEquals(Set.of("Child", "Person"), dependencies.vertices().keySet());
        assertEquals(Map.of("extra", "extra"), dependencies.vertices().get("Child").properties());
        assertTrue(dependencies.vertices().get("Person").properties().isEmpty());
        assertEquals(Set.of("R"), dependencies.edges().keySet());
        assertEquals(Map.of("Child", "Person"), dependencies.identityLabels());
        assertEquals(identity.edges().get("R").sources(), dependencies.edges().get("R").sources());
        assertEquals(identity.edges().get("R").targets(), dependencies.edges().get("R").targets());
    }

    @Test
    void dependencies_keepMissingHeterogeneousPropertiesAndWholeElementFields() throws Exception {
        var property = analyze(schema(), "MATCH (n) RETURN n.age").bindings();
        assertEquals(Map.of("age", "age"), property.vertices().get("person").properties());
        assertTrue(property.vertices().get("software").properties().containsKey("age"));
        assertNull(property.vertices().get("software").properties().get("age"));
        var whole = analyze(schema(), "MATCH (n:person) RETURN n").bindings();
        assertEquals(schema().vertices().get("person").properties(), whole.vertices().get("person").properties());
        assertEquals(Set.of("person"), whole.vertices().keySet());
        assertTrue(whole.edges().isEmpty());
    }

    static Stream<Arguments> invalid() {
        return Stream.of(
                Arguments.of("MATCH (a:missing) WHERE b.age>1 MATCH (b:person) RETURN a", "WHERE 引用了尚未定义的变量 b"),
                Arguments.of("MATCH (a:missing) RETURN a", "未定义的标签 missing"),
                Arguments.of("MATCH (a:person)-[a:knows]->(b) RETURN a", "同一变量不能同时表示点和关系 a"),
                Arguments.of("MATCH (a:person) RETURN z", "未定义的变量 z"),
                Arguments.of("MATCH (a:person) RETURN a.typo", "映射中没有属性 typo"),
                Arguments.of("MATCH (a:person)-[r:knows*1]->(b) RETURN r.weight", "变长关系变量是列表，不能直接读取属性；逐边等值条件请写在关系模式内"),
                Arguments.of("MATCH (a:person)-[r:knows*0]->(b) WHERE ALL(x IN r WHERE x.weight>0) AND x.weight>0 RETURN a", "WHERE 引用了尚未定义的变量 x"),
                Arguments.of("MATCH p=(a:person) WHERE ALL(p IN nodes(p) WHERE length(p)>0) RETURN p", "length 必须引用已定义的路径变量")
        );
    }

    @ParameterizedTest
    @MethodSource("invalid")
    void compile_invalidNamesScopesAndPropertiesPreserveErrorPrecedence(String cypher, String message) throws Exception {
        var schema = schema();
        assertEquals(message, assertThrows(IllegalArgumentException.class, () -> analyze(schema, cypher)).getMessage());
    }
}
