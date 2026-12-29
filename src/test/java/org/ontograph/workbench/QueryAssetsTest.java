package org.ontograph.workbench;

import java.math.*;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SourceFailure;
import org.ontograph.service.GraphService;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QueryAssetsTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    static final String ID = "00000000-0000-4000-8000-000000000001";

    QueryAssets.Content content(String name) {
        return new QueryAssets.Content(name, "说明", "MATCH (n:person {name:$name}) RETURN n.name",
                Map.of("name", new QueryAssets.Parameter(QueryAssets.Type.STRING, true, "\"marko\"")));
    }

    Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    Compiler.Analysis analyze(String cypher, Map<String, Object> arguments) throws Exception {
        return Compiler.analyze(schema(), cypher, arguments, 501, TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT);
    }

    @Test
    void previousRevisionRequiresItsOwnSourceWhenCurrentMappingMoved() throws Exception {
        var store = new WorkbenchStore(state, json);
        var previous = Schema.load(Path.of("examples/multi-database/schema.json"));
        var current = schema();
        store.query("example", ID, 0, content("旧来源"), new QueryAssets.Validation(1, previous, Map.of()));
        store.query("example", ID, 1, content("新来源"), new QueryAssets.Validation(2, current, Map.of()));
        var graphs = mock(GraphService.class);
        doThrow(SourceFailure.denied()).when(graphs).requireReadable(previous);
        var service = new QueryAssetService(store, graphs, QueryAssets.mapper(json));
        assertEquals(2, service.queryAsset("example", ID, null).revision());
        assertThrows(SourceFailure.class, () -> service.queryAsset("example", ID, 1L));
        assertThrows(SourceFailure.class, () -> service.inspectQuery("example", ID, 1, 2, "{}"));
        assertThrows(SourceFailure.class, () -> service.executeQuery("example", ID, 1, 2, "{}", null));
        verify(graphs, never()).schema(anyString());
    }

    @Test
    void parameterContract_defaultsOverridesPrecisionAndInvalidValues() {
        var c = new QueryAssets.Content("精确值", null, "unused", Map.of(
                "id", new QueryAssets.Parameter(QueryAssets.Type.INTEGER, true, "170141183460469231731687303715884105727"),
                "price", new QueryAssets.Parameter(QueryAssets.Type.DECIMAL, false, "1234567890123456.7890"),
                "names", new QueryAssets.Parameter(QueryAssets.Type.STRING_LIST, false, "[]")));
        QueryAssets.validate(c, json);
        var values = QueryAssets.resolve(c, Map.of(), json, false);
        assertEquals(new BigInteger("170141183460469231731687303715884105727"), values.get("id"));
        assertEquals(new BigDecimal("1234567890123456.7890"), values.get("price"));
        assertEquals(BigInteger.ONE, QueryAssets.resolve(c, QueryAssets.supplied(json, "{\"id\":1}"), json, false).get("id"));
        for (String input : List.of("{\"id\":null}", "{\"id\":1.5}", "{\"id\":\"1\"}", "{\"extra\":1}", "{\"names\":[1]}", "{\"price\":true}"))
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.resolve(c, QueryAssets.supplied(json, input), json, false), input);
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.supplied(json, "{\"id\":1,\"id\":2}"));
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.supplied(json, "{} {}"));
        var required = new QueryAssets.Content("x", null, "x", Map.of("v", new QueryAssets.Parameter(QueryAssets.Type.STRING, true, null)));
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.resolve(required, Map.of(), json, false));
        assertEquals("", QueryAssets.resolve(required, Map.of(), json, true).get("v"));
    }

    @Test
    void parameterContract_typeAndDefinitionBoundsRejectBeforePlanning() {
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(new QueryAssets.Content("x", null, "x", null), json));
        for (var definition : List.of(new QueryAssets.Parameter(null, true, null), new QueryAssets.Parameter(QueryAssets.Type.INTEGER, null, null),
                new QueryAssets.Parameter(QueryAssets.Type.STRING, true, "null"), new QueryAssets.Parameter(QueryAssets.Type.NUMBER_LIST, false, "[[]]")))
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(new QueryAssets.Content("x", null, "x", Map.of("x", definition)), json));
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.names(content("x"), Set.of("other")));
    }

    @Test
    void parameterContract_largeDefault_survivesStorageAndUsesCurrentCompilerBudget() throws Exception {
        String cypher = "MATCH (n:person) WHERE n.name IN $names RETURN n.name";
        var content = new QueryAssets.Content("列表查询", null, cypher, Map.of("names",
                new QueryAssets.Parameter(QueryAssets.Type.STRING_LIST, true,
                        json.writeValueAsString(Collections.nCopies(1500, "name")))));
        QueryAssets.validate(content, json);
        var values = QueryAssets.resolve(content, Map.of(), json, true);
        var analysis = Compiler.analyze(schema(), cypher, values, 10,
                TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, 2000);
        QueryAssets.names(content, analysis.parameters());
        var store = new WorkbenchStore(state, json);
        store.query("example", ID, 0, content, new QueryAssets.Validation(1, analysis.bindings(), Map.of()));
        var reopened = new WorkbenchStore(state, json).query("example", ID, 1);
        assertEquals(content, reopened.content());
        var restored = QueryAssets.resolve(reopened.content(), Map.of(), json, false);
        assertEquals(1500, ((List<?>) restored.get("names")).size());
        assertEquals("IN 列表最多允许 1000 个值", assertThrows(IllegalArgumentException.class,
                () -> Compiler.analyze(schema(), cypher, restored, 10,
                        TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, 1000)).getMessage());
        for (var type : List.of(QueryAssets.Type.STRING_LIST, QueryAssets.Type.NUMBER_LIST)) {
            Object item = type == QueryAssets.Type.STRING_LIST ? "name" : 1;
            var definition = new QueryAssets.Content("边界", null, cypher,
                    Map.of("names", new QueryAssets.Parameter(type, true, null)));
            assertEquals(4096, ((List<?>) QueryAssets.resolve(definition,
                    Map.of("names", Collections.nCopies(4096, item)), json, false).get("names")).size());
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.resolve(definition,
                    Map.of("names", Collections.nCopies(4097, item)), json, false));
        }
    }

    @Test
    void compilerReferences_scalarAndElementDistinguishPropertiesAndIgnoreQuotedDollar() throws Exception {
        var a = analyze("MATCH (n:person {name:$name}) RETURN n.age", Map.of("name", "$ignored"));
        assertEquals(Set.of("name"), a.parameters());
        assertEquals(Set.of("person"), a.bindings().vertices().keySet());
        assertEquals(Set.of("name", "age"), a.bindings().vertices().get("person").properties().keySet());
        var count = analyze("MATCH (n:person) RETURN count(n)", Map.of());
        assertTrue(count.bindings().vertices().get("person").properties().isEmpty());
        assertEquals(schema().vertices().get("person").properties(), analyze("MATCH (n:person) RETURN n", Map.of()).bindings().vertices().get("person").properties());
        assertTrue(analyze("MATCH (n:person {name:'$not_parameter'}) RETURN n.name", Map.of()).parameters().isEmpty());
    }

    @Test
    void compilerReferences_frontierAndShortestIncludeEndpointsAndReturnedProperties() throws Exception {
        var path = analyze("MATCH p=(n:person)-[:created*1..2]->(s:software) RETURN p", Map.of()).bindings();
        assertEquals(Set.of("person", "software"), path.vertices().keySet());
        assertTrue(path.edges().get("created").properties().containsKey("weight"));
        assertTrue(path.vertices().get("software").properties().containsKey("lang"));
        var shortest = analyze("MATCH (a:person {name:$a}),(b:software {name:$b}), p=shortestPath((a)-[:created*..3]->(b)) RETURN p", Map.of("a", "marko", "b", "lop")).bindings();
        assertTrue(shortest.edges().get("created").properties().containsKey("weight"));
        assertTrue(shortest.vertices().get("software").properties().containsKey("lang"));
    }

    @Test
    void store_casHistoryFutureAndRestartKeepImmutableRevisions() throws Exception {
        var store = new WorkbenchStore(state, json);
        var validation = new QueryAssets.Validation(1, schema(), Map.of());
        var first = store.query("example", ID, 0, content("第一版"), validation);
        assertEquals(1, first.revision());
        assertThrows(MetadataFailure.class, () -> store.query("example", ID, 0, content("冲突"), validation));
        assertEquals(2, store.query("example", ID, 1, content("第二版"), validation).revision());
        var restarted = new WorkbenchStore(state, json);
        assertEquals("第一版", restarted.query("example", ID, 1).content().name());
        assertEquals("第二版", restarted.query("example", ID).content().name());
        var page = restarted.queryHistory("example", ID, null, 1);
        assertEquals(2, page.items().getFirst().revision());
        assertEquals(2L, page.nextBefore());
        assertEquals(1, restarted.queryHistory("example", ID, page.nextBefore(), 1).items().getFirst().revision());
        Path head = state.resolve(".workbench/queries/example/" + ID + ".json");
        Path history = state.resolve(".workbench/query-history/example/" + ID);
        Files.copy(head, history.resolve("3.json"));
        assertNull(restarted.query("example", ID, 3), "孤立未来文件不可作为已提交修订");
        assertEquals(ID, restarted.queries("example", null, 1).items().getFirst().id());
        assertTrue(restarted.queries("example", ID, 1).items().isEmpty());
        assertEquals(3, restarted.query("example", ID, 2, content("第三版"), validation).revision(), "失败遗留的同号未来候选可以在锁内被替换");
        Files.delete(history.resolve("1.json"));
        assertThrows(java.io.IOException.class, () -> restarted.query("example", ID, 1));
        Files.writeString(head, Files.readString(head).replace("第三版", "被修改"));
        assertThrows(java.io.IOException.class, () -> restarted.query("example", ID));
    }
}
