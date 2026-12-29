package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.planner.DorisScanSql.*;

/** 扫描投影与端点连接的优化不能合并标签身份，或改变最终结果中的重复列。 */
class DorisScanSqlTest {
    @Test
    void typedEndpoint_multipleSingleKeyDomains_exposesSeparateNullSafeHashKeysAndKeepsNativeResidual() throws Exception {
        var schema = Schema.load(java.nio.file.Path.of("examples/graph-analytics/schema.json"));
        for (Direction direction : Direction.values()) {
            var node = new Scan("v0", schema.vertices(), Set.of(), false, Map.of());
            var edge = new Scan("e0", schema.edges(), Set.of(), true, Map.of());
            for (boolean start : List.of(false, true)) {
                String join = typedEndpoint(schema, node, edge, direction, start);
                assertTrue(join.startsWith("v0.kind = e0." + (start ? "src_kind" : "dst_kind")));
                assertEquals(2, join.split(" <=> ", -1).length - 1);
                assertTrue(join.contains(" AND ("));
                assertTrue(join.contains("e0.mapped_label = 'knows'"));
                assertTrue(join.contains("e0.mapped_label = 'uses'"));
                assertTrue(join.contains("v0.mapped_label = 'person'"));
                assertFalse(join.contains("CAST("), "原生端点不能转成公共浮点/字符串键");
                assertFalse(join.contains(".gid"));
            }
            String source = node.source(schema, Direction.OUT);
            assertTrue(source.contains("NULL AS `obj_"), "非本身份域必须补NULL，不能复用其他域的原生值");
        }
    }

    @Test
    void typedEndpoint_multipleRelationsWithCompositeKeysOrIdentityAliases_keepsOriginalFallback() throws Exception {
        var source = Schema.load(java.nio.file.Path.of("examples/composite/schema.json"));
        var edges = new LinkedHashMap<>(source.edges());
        edges.put("SECOND", source.edges().values().iterator().next());
        var composite = new Schema(source.vertices(), edges, source.identityLabels());
        var node = new Scan("v0", composite.vertices(), Set.of(), false, Map.of());
        var edge = new Scan("e0", composite.edges(), Set.of(), true, Map.of());
        assertFalse(typedEndpoint(composite, node, edge, Direction.BOTH, true).contains(" <=> "));

        var modern = Schema.load(java.nio.file.Path.of("examples/modern/schema.json"));
        var vertices = new LinkedHashMap<>(modern.vertices());
        vertices.put("child", modern.vertices().get("person"));
        var inherited = new Schema(vertices, modern.edges(), Map.of("child", "person"));
        var aliases = new Scan("v1", inherited.vertices(), Set.of(), false, Map.of());
        var relations = new Scan("e1", inherited.edges(), Set.of(), true, Map.of());
        assertFalse(typedEndpoint(inherited, aliases, relations, Direction.BOTH, true).contains(" <=> "));
    }

    private Scan scan(String alias) {
        var mapping = GraphFixtures.mapping("people", "id", null, null, null, null, Map.of());
        return new Scan(alias, Map.of("Person", mapping, "Other", mapping),
                new LinkedHashSet<>(), false, new LinkedHashMap<>());
    }

    @Test
    void typedEndpoint_undirectedSingleIdentity_joinsNormalizedNativeKeys() throws Exception {
        var schema = Schema.load(java.nio.file.Path.of("examples/modern/schema.json"));
        // 未标标签的点仍扫描全部类型，只将与边端点相同身份域的键用于连接。
        var node = new Scan("v0", schema.vertices(), Set.of(), false, Map.of());
        var edge = new Scan("e0", Map.of("knows", schema.edges().get("knows")), Set.of(), true, Map.of());
        String start = typedEndpoint(schema, node, edge, Direction.BOTH, true);
        String finish = typedEndpoint(schema, node, edge, Direction.BOTH, false);
        assertEquals("(e0.mapped_label = 'knows' AND v0.mapped_label = 'person' AND v0.`obj_0` = e0.src_id)", start);
        assertEquals("(e0.mapped_label = 'knows' AND v0.mapped_label = 'person' AND v0.`obj_0` = e0.dst_id)", finish);
        String source = edge.source(schema, Direction.BOTH);
        assertTrue(source.contains("`source_id` AS src_id"));
        assertTrue(source.contains("`target_id` AS src_id"));
        // 正反两个扫描分支仍各自保留；自环去重规则不因连接条件简化而消失。
        assertTrue(source.contains("UNION ALL"));
        assertTrue(source.contains("`source_id` <> `target_id`"));
    }

    @Test
    void typedEndpoint_compositeHeterogeneousAndMultipleDomains_keepTypedBranches() throws Exception {
        var composite = Schema.load(java.nio.file.Path.of("examples/composite/schema.json"));
        var person = new Scan("v0", composite.vertices(), Set.of(), false, Map.of());
        var knows = new Scan("e0", composite.edges(), Set.of(), true, Map.of());
        String compositeJoin = typedEndpoint(composite, person, knows, Direction.BOTH, true);
        assertTrue(compositeJoin.contains(" OR "));
        assertTrue(compositeJoin.contains("e0.reversed = 0"));
        assertTrue(compositeJoin.contains("e0.reversed = 1"));
        assertFalse(compositeJoin.contains("e0.src_id"));

        var modern = Schema.load(java.nio.file.Path.of("examples/modern/schema.json"));
        var nodes = new Scan("v0", modern.vertices(), Set.of(), false, Map.of());
        var created = new Scan("e0", Map.of("created", modern.edges().get("created")), Set.of(), true, Map.of());
        String heterogeneous = typedEndpoint(modern, nodes, created, Direction.BOTH, true);
        assertTrue(heterogeneous.contains("e0.reversed = 0"));
        assertTrue(heterogeneous.contains("e0.reversed = 1"));
        assertFalse(heterogeneous.contains("e0.src_id"));
        var multiple = new Scan("e1", modern.edges(), Set.of(), true, Map.of());
        assertFalse(typedEndpoint(modern, nodes, multiple, Direction.BOTH, true).contains("e1.src_id"));
        var single = new Scan("e2", Map.of("knows", modern.edges().get("knows")), Set.of(), true, Map.of());
        assertTrue(typedEndpoint(modern, nodes, single, Direction.OUT, true).contains("e2.reversed = 0"));

        var vertices = new LinkedHashMap<>(modern.vertices());
        vertices.put("child", modern.vertices().get("person"));
        var inherited = new Schema(vertices, modern.edges(), Map.of("child", "person"));
        var aliases = new Scan("v1", inherited.vertices(), Set.of(), false, Map.of());
        String aliasJoin = typedEndpoint(inherited, aliases, single, Direction.BOTH, true);
        assertTrue(aliasJoin.contains("v1.mapped_label = 'child'"));
        assertTrue(aliasJoin.contains("v1.mapped_label = 'person'"));
        assertFalse(aliasJoin.contains("e2.src_id"));
    }

    @Test
    void source_freezesRegistrationAndExposesOnlyReadOnlyViews() throws Exception {
        var schema = Schema.load(java.nio.file.Path.of("examples/modern/schema.json"));
        var types = new LinkedHashMap<>(schema.vertices());
        var fields = new LinkedHashSet<String>();
        var nativeFields = new LinkedHashMap<String, NativeField>();
        var scan = new Scan("v0", types, fields, false, nativeFields);
        scan.property("name");
        var keys = nativeKeys(scan, "person", List.of("person_id"));
        types.clear(); fields.add("unexpected"); nativeFields.clear();
        assertEquals(Set.of("name"), scan.fields());
        assertFalse(scan.types().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> scan.fields().add("other"));
        assertThrows(UnsupportedOperationException.class, () -> scan.nativeFields().clear());
        assertThrows(UnsupportedOperationException.class, () -> scan.types().clear());
        String sql = scan.source(schema, Direction.OUT);
        assertEquals(keys, nativeKeys(scan, "person", List.of("person_id")));
        assertEquals("v0.`p_name`", scan.property("name"));
        assertThrows(IllegalStateException.class, () -> scan.property("age"));
        assertThrows(IllegalStateException.class, () -> scan.nullableProperty("missing"));
        assertThrows(IllegalStateException.class, () -> nativeKeys(scan, "person", List.of("new_id")));
        assertEquals(sql, scan.source(schema, Direction.OUT));
    }

    @Test
    void compile_concurrentRequests_keepIndependentRegistration() throws Exception {
        var schema = Schema.load(java.nio.file.Path.of("examples/modern/schema.json"));
        String query = "MATCH (a:person)-[:knows]->(b:person) RETURN a,b,a.name";
        String expected = Compiler.compile(schema, query).sql();
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 16; i++) tasks.add(executor.submit(() -> Compiler.compile(schema, query).sql()));
            for (var task : tasks) assertEquals(expected, task.get(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void nativeKeys_sameColumnReusesAlias_whileLabelsAndScansRemainIndependent() {
        var first = scan("v0");
        var keys = nativeKeys(first, "Person", List.of("site", "id"));
        assertEquals(List.of("v0.`obj_0`", "v0.`obj_1`"), keys);
        assertEquals(keys, nativeKeys(first, "Person", List.of("site", "id")));
        assertEquals(2, first.nativeFields().size());
        assertEquals(List.of("v0.`obj_2`"), nativeKeys(first, "Other", List.of("id")));
        var second = scan("v1");
        assertEquals(List.of("v1.`obj_0`"), nativeKeys(second, "Person", List.of("id")));
        assertEquals(3, first.nativeFields().size());
        assertEquals(1, second.nativeFields().size());
    }

    @Test
    void nativeKeys_atDistinctColumnBudget_allowsReuseButRejectsNewColumn() {
        var scan = scan("v0");
        for (int index = 0; index < MAX_NATIVE_PROJECTION_COLUMNS; index++)
            nativeKeys(scan, "Person", List.of("c" + index));
        assertEquals(List.of("v0.`obj_0`"), nativeKeys(scan, "Person", List.of("c0")));
        assertEquals("图元素原生投影最多 2048 列", assertThrows(IllegalArgumentException.class,
                () -> nativeKeys(scan, "Person", List.of("overflow"))).getMessage());
        assertEquals(MAX_NATIVE_PROJECTION_COLUMNS, scan.nativeFields().size());
    }

    @Test
    void nativeColumn_repeatedOutput_keepsEachPositionAndFinalProjectionBudget() {
        var scan = scan("v0");
        var projection = new ArrayList<String>();
        for (int index = 0; index < MAX_RESULT_PROJECTION_COLUMNS; index++)
            nativeColumn(scan, "Person", "id", projection);
        assertEquals(Collections.nCopies(MAX_RESULT_PROJECTION_COLUMNS, "v0.`obj_0`"), projection);
        assertEquals(1, scan.nativeFields().size());
        assertEquals("返回属性过多，Doris 扁平投影最多 2048 列", assertThrows(IllegalArgumentException.class,
                () -> nativeColumn(scan, "Person", "id", projection)).getMessage());
    }
}
