package org.ontograph.planner;

import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.planner.DorisScanSql.*;

/** 原生列去重只改变扫描宽度，不合并标签身份或最终结果中的重复列。 */
class DorisScanSqlTest {
    private Scan scan(String alias) {
        var mapping = new Schema.Mapping("people", "id", null, null, null, null, Map.of());
        return new Scan(alias, Map.of("Person", mapping, "Other", mapping),
                new LinkedHashSet<>(), false, new LinkedHashMap<>());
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
