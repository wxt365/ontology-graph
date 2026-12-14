package org.ontograph.executor.sql;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/**
 * 查询内按映射标签批量回填图元素，不跨请求缓存，也不将各标签原生键合并成公共类型。
 */
public final class GraphElements {
    private GraphElements() {
    }

    public record Key(String label, String id) {
    }

    public record Id(String label, Object value) {
        public Key key() {
            return new Key(label, GraphValue.sourceId(value));
        }
    }

    @FunctionalInterface
    public interface Runner {
        List<List<Object>> run(Compiler.Plan query) throws SQLException;
    }

    public static Map<Key, GraphValue> read(Schema schema, boolean edge, Collection<Id> ids, int batchSize,
                                            Map<String, Set<String>> selectedProperties, Query.ResultBudget budget, Runner runner) throws SQLException {
        var wanted = new LinkedHashMap<Key, Id>();
        ids.forEach(id -> wanted.putIfAbsent(id.key(), id));
        var groups = new LinkedHashMap<String, List<Object>>();
        wanted.values().forEach(id -> groups.computeIfAbsent(id.label, key -> new ArrayList<>()).add(id.value));
        var cache = new HashMap<Key, GraphValue>();
        for (var entry : groups.entrySet()) {
            String label = entry.getKey();
            var mapping = (edge ? schema.edges() : schema.vertices()).get(label);
            if (selectedProperties != null) {
                var keys = selectedProperties.getOrDefault(label, Set.of());
                var properties = new LinkedHashMap<String, String>();
                mapping.properties().forEach((key, column) -> {
                    if (keys.contains(key)) properties.put(key, column);
                });
                mapping = mapping.withProperties(properties);
            }
            var values = entry.getValue();
            for (int offset = 0; offset < values.size(); offset += batchSize) {
                var batch = values.subList(offset, Math.min(offset + batchSize, values.size()));
                var fields = new ArrayList<>(List.of("'" + label + "'"));
                fields.addAll(KeySql.columns("", mapping.ids()));
                if (edge) {
                    fields.addAll(KeySql.columns("", mapping.sources()));
                    fields.addAll(KeySql.columns("", mapping.targets()));
                }
                mapping.properties().values().forEach(column -> fields.add(ident(column)));
                var shape = new ResultShape(List.of(new ResultShape.Element(schema, edge, List.of(new ResultShape.ElementType(label, mapping)))));
                var parameters = new ArrayList<Object>();
                var query = new Compiler.Plan("SELECT " + String.join(",", fields) + " FROM " + ident(mapping.table())
                        + " WHERE " + KeySql.in(KeySql.columns("", mapping.ids()), batch, parameters)
                        + " LIMIT " + (batch.size() + 1), parameters, shape);
                for (var row : runner.run(query)) {
                    budget.addRow(row);
                    var value = (GraphValue) row.getFirst();
                    String id = value instanceof GraphValue.Vertex vertex ? vertex.id() : ((GraphValue.Edge) value).id();
                    var key = new Key(label, id);
                    if (!wanted.containsKey(key)) throw new SQLException("图元素回填返回了未请求的 ID");
                    if (cache.putIfAbsent(key, value) != null)
                        throw new SQLException("图映射源 ID 不唯一，请检查源数据");
                }
            }
        }
        return cache;
    }

    public static GraphValue required(Map<Key, GraphValue> values, Id id) throws SQLException {
        var value = values.get(id.key());
        if (value == null) throw new SQLException("遍历期间图元素已不存在，请重试查询");
        return value;
    }
}
