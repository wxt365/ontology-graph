package org.ontograph.planner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;
import org.ontograph.executor.frontier.ShortestPath;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 提取Doris SQL职责前固定的公开编译合同；基线不随实现自动更新。
 * 原生投影去重和无向单键等值连接仅在独立文件覆盖已复核的SQL/计划哈希，
 * 参数、形状、依赖和执行策略仍使用原合同。
 */
class CompilerContractTest {
    static final JsonMapper JSON = JsonMapper.builder().enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    record Case(String id, String schema, String cypher, Map<String, Object> arguments) {
        @Override
        public String toString() {
            return id;
        }
    }

    static Stream<Case> cases() {
        return Stream.of(
                new Case("literal-order", "modern", "MATCH (a:person {name:$name})-[r:knows]->(b:person) WHERE r.weight>=0.75 AND b.age IN $ages RETURN b.name,b.age ORDER BY b.age DESC SKIP 1 LIMIT 3", Map.of("name", "x' OR 1=1 --", "ages", List.of(20L, 30L))),
                new Case("outgoing-elements", "modern", "MATCH p=(a:person)-[r:knows]->(b:person) RETURN a,r,p,b.age", Map.of()),
                new Case("incoming-heterogeneous", "modern", "MATCH (a:software)<-[r:created]-(b:person) RETURN a,r,b", Map.of()),
                new Case("undirected-path-distinct", "modern", "MATCH p=(a:person)-[:knows]-(b:person) RETURN count(DISTINCT p)", Map.of()),
                new Case("unlabelled-properties", "modern", "MATCH (n) RETURN n.name,n.age ORDER BY n.name LIMIT 0", Map.of()),
                new Case("multiple-patterns", "modern", "MATCH (a:person)-[r:knows]->(b:person), (a)-[s:created]->(c:software) RETURN a,r,s,c", Map.of()),
                new Case("composite-elements", "composite", "MATCH p=(a:Person)-[r:KNOWS]-(b:Person) RETURN a,r,p,count(DISTINCT a)", Map.of()),
                new Case("empty-relations", "empty", "MATCH (a)-[r]->(b) RETURN count(r)", Map.of()),
                new Case("identity-members", "identity", "MATCH p=(a)-[r:R]-(b) RETURN a,r,p", Map.of()),
                new Case("identity-shared-variable", "identity", "MATCH (a:Person) MATCH (a:Child) RETURN a.extra", Map.of()),
                new Case("frontier-composite", "composite", "MATCH p=(a:Person)-[r:KNOWS*0..3]->(b:Person) RETURN p,r,length(p),b.name", Map.of()),
                new Case("frontier-quantifier", "modern", "MATCH p=(a:person {name:$name})-[r:knows*0..3]-(b:person) WHERE ALL(e IN r WHERE e.weight >= $weight) RETURN p,r,b.name", Map.of("name", "marko", "weight", new java.math.BigDecimal("0.500"))),
                new Case("frontier-deep-fixed", "modern", "MATCH p=(a:person)-[:knows]->(b:person)-[:knows]->(c:person)-[:knows]->(d:person)-[:knows]->(e:person) RETURN p", Map.of()),
                new Case("shortest-composite", "composite", "MATCH (a:Person {site:$site,localId:$start}), (b:Person {site:$site,localId:$finish}), p=shortestPath((a)-[:KNOWS*..3]-(b)) RETURN p,length(p),a,b.name", Map.of("site", "图", "start", new java.math.BigInteger("9223372036854775808"), "finish", 2L))
        );
    }

    static Schema schema(String name) throws Exception {
        if (name.equals("identity")) return JSON.readValue("""
                {"vertices":{
                  "Person":{"catalog":"internal","database":"graph_demo","table":"people","id":"id","properties":{"name":"name"}},
                  "Child":{"catalog":"internal","database":"graph_demo","table":"children","id":"id","properties":{"extra":"extra"}}},
                 "edges":{"R":{"catalog":"internal","database":"graph_demo","table":"relations","id":"id","from":"Child","to":"Child","src":"source_id","dst":"target_id","properties":{}}},
                 "identityLabels":{"Child":"Person"}}
                """, Schema.class);
        var schema = Schema.load(Path.of("examples", name.equals("empty") ? "modern" : name, "schema.json"));
        return name.equals("empty") ? new Schema(schema.vertices(), Map.of()) : schema;
    }

    static String digest(Object value) throws Exception {
        byte[] bytes = value instanceof String text ? text.getBytes(StandardCharsets.UTF_8) : JSON.writeValueAsBytes(value);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    static void plan(Map<String, Object> target, String name, Compiler.Plan plan) throws Exception {
        var value = new LinkedHashMap<String, Object>();
        value.put("sqlSha256", digest(plan.sql()));
        value.put("parameters", plan.parameters().stream().map(item -> item.getClass().getName() + ":" + item).toList());
        value.put("shape", JSON.valueToTree(plan.shape()));
        target.put(name, value);
    }

    static JsonNode evidence(Case item) throws Exception {
        var schema = schema(item.schema());
        var analysis = Compiler.analyze(schema, item.cypher(), item.arguments(), 501, TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT);
        var query = analysis.query();
        var execution = query.execution();
        // 普通编译和资产依赖分析必须得到相同的执行计划。
        assertEquals(query, Compiler.compile(schema, item.cypher(), item.arguments(), 501));
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("execution", execution.getClass().getSimpleName());
        evidence.put("columns", query.columns());
        evidence.put("parameterNames", new TreeSet<>(analysis.parameters()));
        evidence.put("bindings", JSON.valueToTree(analysis.bindings()));
        // 包括策略、预算、路径段、共享变量、列表来源和全部SQL，避免只检查最终SQL而漏掉种子/量词计划。
        evidence.put("executionSha256", digest(execution));
        var plans = new LinkedHashMap<String, Object>();
        if (execution instanceof Compiler.Plan sql) plan(plans, "result", sql);
        else if (execution instanceof VariablePath path) {
            for (int index = 0; index < path.patterns().size(); index++)
                plan(plans, "seed-" + index, path.patterns().get(index).seeds());
            for (int index = 0; index < path.listRules().size(); index++)
                plan(plans, "rule-" + index, path.listRules().get(index).evaluation());
            plan(plans, "result", path.result());
        } else if (execution instanceof ShortestPath shortest) {
            plan(plans, "start", shortest.start());
            plan(plans, "finish", shortest.finish());
        } else fail("未记录的执行策略");
        evidence.put("plans", plans);
        return JSON.valueToTree(evidence);
    }

    private static JsonNode expected() throws Exception {
        try (var original = CompilerContractTest.class.getResourceAsStream("/planner/compiler-contract.json");
             var optimized = CompilerContractTest.class.getResourceAsStream("/planner/compiler-projection-hashes.json")) {
            assertNotNull(original, "缺少提取前编译合同基线");
            assertNotNull(optimized, "缺少投影去重哈希合同");
            var baseline = JSON.readTree(original);
            applyHashes(baseline, JSON.readTree(optimized));
            // 依赖和结果形状中的每张物理表均绑定同一个示例库，其余字段保持原合同。
            for (var mapping : baseline.findParents("table")) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) mapping)
                        .put("catalog", "internal").put("database", "graph_demo");
            }
            try (var qualified = CompilerContractTest.class.getResourceAsStream("/planner/compiler-qualified-hashes.json")) {
                assertNotNull(qualified);
                applyHashes(baseline, JSON.readTree(qualified));
            }
            return baseline;
        }
    }

    private static void applyHashes(JsonNode baseline, JsonNode changes) {
        for (var change : changes.properties()) {
            var expected = baseline.get(change.getKey());
            assertNotNull(expected, change.getKey());
            var patch = change.getValue();
            // 只允许覆盖哈希，禁止顺便改变参数顺序、结果形状、映射依赖和执行策略。
            assertEquals(Set.of("executionSha256", "plans"), patch.propertyStream()
                    .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
            replaceHash(expected, patch, "executionSha256");
            for (var plan : patch.get("plans").properties()) {
                assertEquals(Set.of("sqlSha256"), plan.getValue().propertyStream()
                        .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
                var originalPlan = expected.get("plans").get(plan.getKey());
                assertNotNull(originalPlan, plan.getKey());
                replaceHash(originalPlan, plan.getValue(), "sqlSha256");
            }
        }
    }

    private static void replaceHash(JsonNode original, JsonNode patch, String name) {
        String value = patch.get(name).textValue();
        assertNotNull(value);
        assertTrue(value.matches("[0-9a-f]{64}"));
        assertNotEquals(original.get(name).textValue(), value, "只记录实际改变的哈希");
        ((com.fasterxml.jackson.databind.node.ObjectNode) original).put(name, value);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void compile_preservesReviewedSqlParametersShapeDependenciesAndStrategy(Case item) throws Exception {
        var expected = expected().get(item.id());
        assertNotNull(expected, item.id());
        assertEquals(expected, evidence(item), item.id());
    }

    @Test
    void compile_concurrentRequestsKeepScanProjectionAndDependenciesIsolated() throws Exception {
        JsonNode baseline = expected();
        var ready = new java.util.concurrent.CountDownLatch(4);
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<java.util.concurrent.Future<?>>();
            for (int worker = 0; worker < 4; worker++)
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        assertTrue(start.await(10, java.util.concurrent.TimeUnit.SECONDS));
                        for (var item : cases().toList())
                            assertEquals(baseline.get(item.id()), evidence(item), item.id());
                    } catch (Exception error) {
                        throw new AssertionError(error);
                    }
                }));
            assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS));
            start.countDown();
            for (var task : tasks) task.get(20, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            start.countDown();
        }
    }
}
