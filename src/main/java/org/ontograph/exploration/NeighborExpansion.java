package org.ontograph.exploration;

import java.security.*;
import java.sql.SQLException;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.Compiler;
import org.ontograph.service.GraphService;

import static org.ontograph.metadata.Schema.ident;

/**
 * 按关系类型及原生边键进行有界续页；不同键域不经公共字符串列UNION。
 */
public final class NeighborExpansion {
    public enum Direction {OUT, IN, BOTH}

    public record Page(GraphService.Result result, String nextCursor, int edges, int neighbors,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String instanceId) {
        public Page(GraphService.Result result, String nextCursor, int edges, int neighbors) {
            this(result, nextCursor, edges, neighbors, null);
        }
    }

    public record Rows(List<String> columns, List<List<Object>> rows, String nextCursor, int edges, int neighbors) {
    }

    private record Binding(String graph, long version, String elementId, String label, Direction direction,
                           List<String> types, int limit) {
    }

    private record Cursor(String binding, String label, List<String> key) {
    }

    public record Request(ElementLookup.Target target, Direction direction, List<String> labels, int limit,
                          String binding, Cursor cursor, Schema schema) {
    }

    private record Item(String label, Object key, GraphValue.Edge edge, GraphElements.Id neighbor) {
    }

    private final ObjectMapper json = Schema.strictMapper(new ObjectMapper());
    private final byte[] secret = new byte[32];

    public NeighborExpansion() {
        new SecureRandom().nextBytes(secret);
    }

    public Request prepare(String graph, long version, Schema schema, String elementId, String selectedLabel,
                           Direction direction, List<String> types, int limit, String cursor) {
        if (direction == null || limit < 1 || limit > 100) throw invalid();
        var target = ElementLookup.decode(graph, schema, elementId, selectedLabel);
        var requested = new TreeSet<String>();
        if (types != null) {
            if (types.size() > 128) throw invalid();
            for (String type : types)
                if (type == null || !schema.edges().containsKey(type) || !requested.add(type)) throw invalid();
        }
        var labels = (requested.isEmpty() ? schema.edges().keySet() : requested).stream().filter(label -> {
            var edge = schema.edges().get(label);
            return direction != Direction.IN && schema.identityLabel(edge.from()).equals(target.identity())
                    || direction != Direction.OUT && schema.identityLabel(edge.to()).equals(target.identity());
        }).sorted().toList();
        if (labels.size() > 128) throw new Query.TraversalLimit("一次邻居展开最多涉及128种关系，请缩小关系筛选");
        var vertices = new LinkedHashMap<>(target.selected(schema).vertices());
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        for (String label : labels) {
            var edge = schema.edges().get(label);
            edges.put(label, edge);
            for (String endpoint : List.of(edge.from(), edge.to())) {
                vertices.put(endpoint, schema.vertices().get(endpoint));
                String primary = schema.identityLabel(endpoint);
                vertices.put(primary, schema.vertices().get(primary));
            }
        }
        var identities = new LinkedHashMap<String, String>();
        vertices.keySet().forEach(label -> {
            if (!schema.identityLabel(label).equals(label)) identities.put(label, schema.identityLabel(label));
        });
        String binding = digest(new Binding(graph, version, elementId, target.label(), direction, List.copyOf(requested), limit));
        Cursor after = cursor == null ? null : decode(cursor);
        if (after != null && (!binding.equals(after.binding()) || !labels.contains(after.label()) || after.key() == null
                || after.key().size() != schema.edges().get(after.label()).ids().size() || after.key().stream().anyMatch(Objects::isNull)))
            throw invalid();
        return new Request(target, direction, labels, limit, binding, after, new Schema(vertices, edges, identities));
    }

    public Rows read(Request request, Map<String, Map<String, String>> columns, GraphElements.Runner runner) throws SQLException {
        return read(request, columns, runner, new Query.ResultBudget());
    }

    public Rows read(Request request, Map<String, Map<String, String>> columns, GraphElements.Runner runner,
            Query.ResultBudget budget) throws SQLException {
        var schema = request.schema();
        var start = ElementLookup.read(schema, request.target(), columns, budget, runner);
        Object startKey = request.target().key(schema, columns);
        String startId = GraphValue.elementId(false, request.target().identity(), startKey);
        var items = new ArrayList<Item>();
        var seen = new HashSet<String>();
        for (String label : request.labels()) {
            var after = request.cursor();
            if (after != null && label.compareTo(after.label()) < 0) continue;
            var edge = schema.edges().get(label);
            Object afterKey = after != null && label.equals(after.label()) ? key(after.key(), edge, columns) : null;
            var rows = runner.run(plan(schema, label, request.target().identity(), startKey, request.direction(), afterKey, request.limit() + 1 - items.size()));
            for (var row : rows) {
                budget.addRow(row);
                var value = (GraphValue.Edge) row.get(3);
                if (!seen.add(value.elementId())) throw new SQLException("图映射源边ID不唯一，请检查源数据");
                boolean outgoing = request.direction() != Direction.IN && startId.equals(value.source());
                boolean incoming = request.direction() != Direction.OUT && startId.equals(value.target());
                if (!outgoing && !incoming) throw new SQLException("邻居查询返回了不属于起点的边");
                // OR端点条件只扫描一次自环；真实边方向始终保留，邻居按本次遍历方向选择。
                var neighbor = new GraphElements.Id(outgoing ? edge.to() : edge.from(), row.get(outgoing ? 2 : 1));
                items.add(new Item(label, row.getFirst(), value, neighbor));
            }
            if (items.size() > request.limit()) break;
        }
        boolean more = items.size() > request.limit();
        var page = items.subList(0, Math.min(request.limit(), items.size()));
        var vertices = GraphElements.read(schema, false, page.stream().map(Item::neighbor).toList(), 100, null, budget, runner);
        var rows = new ArrayList<List<Object>>();
        var neighbors = new HashSet<String>();
        for (var item : page) {
            var vertex = (GraphValue.Vertex) GraphElements.required(vertices, item.neighbor());
            neighbors.add(vertex.elementId());
            var row = List.<Object>of(start, item.edge(), vertex);
            budget.addRow(row);
            rows.add(row);
        }
        String next = null;
        if (more) {
            var last = page.getLast();
            var parts = GraphKey.parts(last.key(), schema.edges().get(last.label()).ids().size()).stream().map(GraphValue::sourceId).toList();
            next = encode(new Cursor(request.binding(), last.label(), parts));
        }
        return new Rows(List.of("vertex", "edge", "neighbor"), rows, next, rows.size(), neighbors.size());
    }

    private static Object key(List<String> parts, Schema.Mapping mapping, Map<String, Map<String, String>> columns) {
        var values = new ArrayList<Object>();
        for (int i = 0; i < parts.size(); i++)
            values.add(ElementLookup.nativeValue(parts.get(i), columns.get(mapping.source().key()).get(mapping.ids().get(i))));
        return values.size() == 1 ? values.getFirst() : new GraphKey.Tuple(values);
    }

    static Compiler.Plan plan(Schema schema, String label, String identity, Object start, Direction direction, Object after, int limit) throws SQLException {
        var edge = schema.edges().get(label);
        var ids = KeySql.columns("e", edge.ids());
        var src = KeySql.columns("e", edge.sources());
        var dst = KeySql.columns("e", edge.targets());
        var parameters = new ArrayList<Object>();
        var alternatives = new ArrayList<String>();
        if (direction != Direction.IN && schema.identityLabel(edge.from()).equals(identity)) {
            alternatives.add("(" + KeySql.equal(src, Collections.nCopies(src.size(), "?")) + ")");
            parameters.addAll(GraphKey.parts(start, src.size()));
        }
        if (direction != Direction.OUT && schema.identityLabel(edge.to()).equals(identity)) {
            alternatives.add("(" + KeySql.equal(dst, Collections.nCopies(dst.size(), "?")) + ")");
            parameters.addAll(GraphKey.parts(start, dst.size()));
        }
        var source = schema.vertices().get(edge.from());
        var target = schema.vertices().get(edge.to());
        String where = "(" + String.join(" OR ", alternatives) + ") AND EXISTS (SELECT 1 FROM " + source.source().sql() + " a WHERE "
                + KeySql.equal(src, KeySql.columns("a", source.ids())) + ") AND EXISTS (SELECT 1 FROM " + target.source().sql() + " b WHERE "
                + KeySql.equal(dst, KeySql.columns("b", target.ids())) + ")";
        if (after != null) where += " AND (" + greater(ids, GraphKey.parts(after, ids.size()), parameters) + ")";
        var fields = new ArrayList<String>();
        fields.addAll(ids);
        fields.addAll(src);
        fields.addAll(dst);
        fields.add("'" + label + "'");
        fields.addAll(ids);
        fields.addAll(src);
        fields.addAll(dst);
        edge.properties().values().forEach(column -> fields.add("e." + ident(column)));
        if (fields.size() > 2048) throw new Query.TraversalLimit("邻居展开投影超过2048列，请缩小关系属性映射");
        var element = new ResultShape.Element(schema, true, List.of(new ResultShape.ElementType(label, edge)));
        return new Compiler.Plan("SELECT " + String.join(",", fields) + " FROM " + edge.source().sql() + " e WHERE " + where
                + " ORDER BY " + String.join(",", ids) + " LIMIT " + limit, parameters,
                new ResultShape(List.of(new ResultShape.Key(ids.size()), new ResultShape.Key(src.size()), new ResultShape.Key(dst.size()), element)));
    }

    /**
     * Doris不使用行值比较；按原生键分量构造字典序续页，避免OFFSET扫描前页。
     */
    private static String greater(List<String> columns, List<Object> values, List<Object> parameters) {
        var terms = new ArrayList<String>();
        for (int i = 0; i < columns.size(); i++) {
            var prefix = new ArrayList<String>();
            for (int j = 0; j < i; j++) {
                prefix.add(columns.get(j) + " = ?");
                parameters.add(values.get(j));
            }
            prefix.add(columns.get(i) + " > ?");
            parameters.add(values.get(i));
            terms.add("(" + String.join(" AND ", prefix) + ")");
        }
        return String.join(" OR ", terms);
    }

    private byte[] bytes(Object value) {
        try {
            return json.writeValueAsBytes(value);
        } catch (java.io.IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(value)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private byte[] sign(byte[] bytes) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(bytes);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    private String encode(Cursor value) {
        byte[] body = bytes(value);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString(body) + "." + encoder.encodeToString(sign(body));
    }

    private Cursor decode(String token) {
        if (token.length() > 700000) throw invalid();
        try {
            var parts = token.split("\\.", -1);
            if (parts.length != 2) throw invalid();
            byte[] body = Base64.getUrlDecoder().decode(parts[0]), signature = Base64.getUrlDecoder().decode(parts[1]);
            var encoder = Base64.getUrlEncoder().withoutPadding();
            if (signature.length != 32 || !encoder.encodeToString(body).equals(parts[0]) || !encoder.encodeToString(signature).equals(parts[1]) || !MessageDigest.isEqual(sign(body), signature))
                throw invalid();
            var value = json.readValue(body, Cursor.class);
            if (value == null || value.label() == null) throw invalid();
            return value;
        } catch (java.io.IOException | IllegalArgumentException error) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("邻居方向、关系筛选、分页上限或续页游标不合法；游标必须属于同实例同一探索条件");
    }
}
