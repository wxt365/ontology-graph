package org.ontograph;

import java.nio.file.Path;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.ReachabilityProcedure;

/** 静态夹具及独立逐源BFS对照；测试引用正式夹具，ref不进入公开API。 */
public final class ReachabilityFixture {
    public final JsonNode document;
    public final Map<String, JsonNode> vertices = new LinkedHashMap<>();
    public final Schema schema;

    public ReachabilityFixture() throws Exception {
        document = new ObjectMapper().readTree(Path.of("docs/testing/multi-source-reachability-cases.json").toFile());
        var mappings = new LinkedHashMap<String, Schema.Mapping>();
        for (var vertex : document.get("vertices")) {
            vertices.put(vertex.get("ref").asText(), vertex);
            String label = vertex.get("label").asText();
            mappings.put(label, GraphFixtures.mapping(label.toLowerCase(Locale.ROOT), "id", null, null, null, null, Map.of()));
        }
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        document.get("relationshipMappings").fields().forEachRemaining(entry -> edges.put(entry.getKey(),
                GraphFixtures.mapping(entry.getKey().toLowerCase(Locale.ROOT), "id", entry.getValue().get("from").asText(),
                        entry.getValue().get("to").asText(), "src", "dst", Map.of())));
        schema = new Schema(mappings, edges);
    }

    public String id(String ref) {
        var vertex = vertices.get(ref);
        return ElementLookup.scope("impact") + GraphValue.elementId(false, vertex.get("label").asText(), vertex.get("id").asText());
    }

    public List<String> types(JsonNode test) {
        var result = new ArrayList<String>();
        test.get("relationshipTypes").forEach(value -> result.add(value.asText()));
        return result;
    }

    public ReachabilityProcedure.Options options(JsonNode test) {
        var sources = new ArrayList<ReachabilityProcedure.Source>();
        test.get("sources").forEach(ref -> sources.add(new ReachabilityProcedure.Source(id(ref.asText()), null)));
        return new ReachabilityProcedure.Options(1, sources, ReachabilityProcedure.Direction.valueOf(test.get("direction").asText()),
                types(test), test.get("maxHops").asInt());
    }

    public Map<String, Map<String, String>> columns() {
        var columns = new HashMap<String, Map<String, String>>();
        schema.vertices().values().forEach(mapping -> columns.put(mapping.source().key(), Map.of("id", "varchar(32)")));
        return columns;
    }

    public List<List<Object>> expected(JsonNode test) {
        var result = new ArrayList<List<Object>>();
        test.get("expectedRows").forEach(row -> result.add(List.of(id(row.get(0).asText()), row.get(1).asLong(), id(row.get(2).asText()))));
        return sorted(result);
    }

    /** 每个起点独立BFS，最后按距离、规范来源合并；不调用被测多源执行器。 */
    public List<List<Object>> oracle(JsonNode test) {
        var best = new HashMap<String, List<Object>>();
        String direction = test.get("direction").asText();
        var types = types(test);
        for (var source : test.get("sources")) {
            String start = source.asText();
            var distances = new HashMap<String, Long>();
            var queue = new ArrayDeque<String>();
            queue.add(start); distances.put(start, 0L);
            while (!queue.isEmpty()) {
                String current = queue.removeFirst();
                long distance = distances.get(current);
                if (distance == test.get("maxHops").asInt()) continue;
                for (var edge : document.get("edges")) {
                    if (!types.isEmpty() && !types.contains(edge.get("type").asText())) continue;
                    String from = edge.get("source").asText(), to = edge.get("target").asText();
                    String next = !direction.equals("IN") && current.equals(from) ? to
                            : !direction.equals("OUT") && current.equals(to) ? from : null;
                    if (next != null && vertices.containsKey(next) && distances.putIfAbsent(next, distance + 1) == null) queue.add(next);
                }
            }
            distances.forEach((ref, distance) -> {
                List<Object> row = List.of(id(ref), distance, id(start));
                var previous = best.get(ref);
                if (previous == null || distance < (Long) previous.get(1)
                        || distance == (Long) previous.get(1) && id(start).compareTo((String) previous.get(2)) < 0) best.put(ref, row);
            });
        }
        return sorted(new ArrayList<>(best.values()));
    }

    public static List<List<Object>> sorted(List<List<Object>> rows) {
        return rows.stream().sorted(Comparator.<List<Object>>comparingLong(row -> (Long) row.get(1))
                .thenComparing(row -> (String) row.get(0))).toList();
    }

    /** 有限假表读取器只执行计划中的选择/去重/上限；真实SQL另由Doris集成测试验证。 */
    public GraphElements.Runner runner(Random random) {
        return plan -> {
            var rows = new ArrayList<List<Object>>();
            if (!plan.sql().contains("SELECT DISTINCT")) {
                for (var vertex : vertices.values())
                    if (plan.sql().contains("FROM `internal`.`graph_demo`.`" + vertex.get("label").asText().toLowerCase(Locale.ROOT) + "` v")
                            && plan.parameters().contains(vertex.get("id").asText())) rows.add(List.of(vertex.get("id").asText()));
            } else {
                boolean reverse = plan.sql().startsWith("SELECT DISTINCT e.`dst`");
                var distinct = new HashSet<List<Object>>();
                for (var edge : document.get("edges")) {
                    if (!plan.sql().contains("FROM `internal`.`graph_demo`.`" + edge.get("type").asText().toLowerCase(Locale.ROOT) + "` e")) continue;
                    String a = edge.get(reverse ? "target" : "source").asText(), b = edge.get(reverse ? "source" : "target").asText();
                    if (!vertices.containsKey(a) || !vertices.containsKey(b)) continue;
                    Object from = vertices.get(a).get("id").asText(), to = vertices.get(b).get("id").asText();
                    if (plan.parameters().contains(from) && (!plan.sql().contains(" <>") || !from.equals(to))) distinct.add(List.of(from, to));
                }
                rows.addAll(distinct);
            }
            Collections.shuffle(rows, random);
            int limit = Integer.parseInt(plan.sql().substring(plan.sql().lastIndexOf(" LIMIT ") + 7));
            return List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
        };
    }
}
