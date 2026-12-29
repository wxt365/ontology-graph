package org.ontograph.metadata;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.observability.QueryObservation;

/**
 * 发布和草稿共用的Doris列/键类型校验；本次调用的元数据缓存与取消预算不跨请求复用。
 */
final class DorisSchemaValidator {
    private DorisSchemaValidator() {
    }

    static void validate(Schema schema, Connection db) throws SQLException {
        // 发布只校验表、视图和列元数据。ID 唯一性及身份标签的 ID 子集约束由源数据保证。
        validate(schema, db, new HashMap<>(), Long.MAX_VALUE, null);
    }

    /**
     * 草稿检查复用发布校验与本次请求内的元数据缓存；不将缓存跨查询或跨修订复用。
     */
    static void validate(Schema schema, Connection db, Map<String, Map<String, String>> tables,
                         long deadline, QueryCancellation cancellation) throws SQLException {
        metadataBudget(deadline, cancellation);
        for (var entry : schema.vertices().entrySet())
            validateElement(db, tables, "vertices." + entry.getKey(), entry.getValue(), deadline, cancellation);
        for (var entry : schema.identityLabels().entrySet()) {
            var vertex = schema.vertices().get(entry.getKey());
            var identity = schema.vertices().get(entry.getValue());
            checkEndpoint(entry.getKey(), tables.get(vertex.source().key()), vertex.ids(), identity, tables);
        }
        for (var entry : schema.edges().entrySet()) {
            String label = "edges." + entry.getKey();
            var edge = entry.getValue();
            var cols = validateElement(db, tables, label, edge, deadline, cancellation);
            checkEndpoint(label + (edge.srcColumns() == null ? ".src" : ".srcColumns"), cols, edge.sources(), schema.vertices().get(edge.from()), tables);
            checkEndpoint(label + (edge.dstColumns() == null ? ".dst" : ".dstColumns"), cols, edge.targets(), schema.vertices().get(edge.to()), tables);
        }
        metadataBudget(deadline, cancellation);
    }

    /** 影响范围仅需当前请求内的原生键类型。DESC 由 FE 直接返回，不调度列目录扫描。 */
    static Map<String, Map<String, String>> nativeColumns(Schema schema, Connection db, long deadline,
                                                          QueryCancellation cancellation) throws SQLException {
        var tables = new HashMap<String, Map<String, String>>();
        var mappings = new ArrayList<>(schema.vertices().values());
        mappings.addAll(schema.edges().values());
        for (var mapping : mappings) {
            if (tables.containsKey(mapping.source().key())) continue;
            var columns = new HashMap<String, String>();
            describe(db, mapping.source(), columns, null, deadline, cancellation);
            tables.put(mapping.source().key(), columns);
        }
        validate(schema, db, tables, deadline, cancellation);
        return tables;
    }

    private static Map<String, String> validateElement(Connection db, Map<String, Map<String, String>> tables,
                                                       String label, Schema.Mapping element, long deadline, QueryCancellation cancellation) throws SQLException {
        metadataBudget(deadline, cancellation);
        // 同一物理表可供多个标签使用，本次发布只读取一次其列定义。
        var columns = tables.get(element.source().key());
        if (columns == null && !SourceRef.INTERNAL.equals(element.catalog())) {
            columns = new HashMap<>();
            try {
                describe(db, element.source(), columns, null, deadline, cancellation);
            } catch (SQLException error) {
                if (SourceFailure.denied(error)) throw SourceFailure.denied();
                if (!SourceAccess.missing(error)) throw error;
                throw new IllegalArgumentException(label + ".table 找不到 Doris 表或视图");
            }
            tables.put(element.source().key(), columns);
        }
        if (columns == null) {
            columns = new HashMap<>();
            try (var call = cancellation == null ? QueryObservation.StatementCall.NONE : cancellation.statement()) {
                var stmt = db.prepareStatement("SELECT COLUMN_NAME, COLUMN_TYPE FROM " + Schema.ident(element.catalog())
                        + ".information_schema.columns WHERE TABLE_NAME = ? AND TABLE_CATALOG = ? AND TABLE_SCHEMA = ?");
                try (var closedStatement = QueryCancellation.closing(cancellation, stmt)) {
                    long remaining = deadline == Long.MAX_VALUE ? java.util.concurrent.TimeUnit.SECONDS.toNanos(5) : deadline - System.nanoTime();
                    stmt.setQueryTimeout((int) Math.max(1, Math.min(5, java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(Math.max(0, remaining - 1)) + 1)));
                    stmt.setString(1, element.table());
                    stmt.setString(2, element.catalog());
                    stmt.setString(3, element.database());
                    try (var registered = cancellation == null ? null : cancellation.register(stmt)) {
                        call.executing();
                        var rows = stmt.executeQuery();
                        try (var closedRows = QueryCancellation.closing(cancellation, rows)) {
                            while (rows.next()) {
                                call.row();
                                metadataBudget(deadline, cancellation);
                                columns.put(rows.getString(1), rows.getString(2));
                            }
                        }
                    }
                }
                call.success();
            }
            resolveNativeBoolean(db, element.source(), columns, deadline, cancellation);
            tables.put(element.source().key(), columns);
        }
        metadataBudget(deadline, cancellation);
        if (columns.isEmpty()) {
            // 目录对无权限和不存在可能都为空。只读探测区分可辨认的错误，绝不退回原库。
            try {
                SourceAccess.execute(db, "SELECT 1 FROM " + element.source().sql() + " LIMIT 0", deadline);
            } catch (SQLException failure) {
                if (SourceFailure.denied(failure)) throw SourceFailure.denied();
                if (!SourceAccess.missing(failure)) throw failure;
            }
        }
        if (columns.isEmpty()) throw new IllegalArgumentException(label + ".table 找不到 Doris 表或视图 " + element.source().key());
        for (int i = 0; i < element.ids().size(); i++) {
            String key = element.ids().get(i);
            String path = label + (element.idColumns() == null ? ".id" : ".idColumns[" + i + "]");
            String type = column(path, columns, key).toLowerCase(Locale.ROOT).replace(" ", "");
            if (!type.matches("(tinyint|smallint|int|integer|bigint|largeint)(\\(\\d+\\))?"
                    + "|decimal(v2|v3)?\\(\\d+,\\d+\\)|char\\(\\d+\\)|varchar\\(\\d+\\)|string|text"))
                throw new IllegalArgumentException(path + " (" + key + ") 的身份键类型 " + type + " 不支持，仅允许整数、DECIMAL 和字符串");
        }
        for (var property : element.properties().entrySet())
            column(label + ".properties." + property.getKey(), columns, property.getValue());
        return columns;
    }

    private static void metadataBudget(long deadline, QueryCancellation cancellation) throws SQLException {
        if (cancellation != null) cancellation.check();
        if (deadline != Long.MAX_VALUE && deadline - System.nanoTime() <= 0)
            throw new java.sql.SQLTimeoutException("草稿元数据检查预算已耗尽");
    }

    /**
     * Doris 的兼容协议把 BOOLEAN 显示为 tinyint(1)；用原生 DESC 确认，不能当作整数键。
     */
    private static void resolveNativeBoolean(Connection db, SourceRef table, Map<String, String> columns,
                                             long deadline, QueryCancellation cancellation) throws SQLException {
        var ambiguous = new HashSet<String>();
        columns.forEach((name, type) -> {
            if (type != null && type.replace(" ", "").equalsIgnoreCase("tinyint(1)")) ambiguous.add(name);
        });
        if (ambiguous.isEmpty()) return;
        describe(db, table, columns, ambiguous, deadline, cancellation);
    }

    private static void describe(Connection db, SourceRef table, Map<String, String> columns, Set<String> ambiguous,
                                 long deadline, QueryCancellation cancellation) throws SQLException {
        metadataBudget(deadline, cancellation);
        try (var call = cancellation == null ? QueryObservation.StatementCall.NONE : cancellation.statement()) {
            var statement = db.prepareStatement("DESC " + table.sql());
            try (var closedStatement = QueryCancellation.closing(cancellation, statement)) {
                long remaining = deadline == Long.MAX_VALUE ? java.util.concurrent.TimeUnit.SECONDS.toNanos(5) : deadline - System.nanoTime();
                statement.setQueryTimeout((int) Math.max(1, Math.min(5, java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(Math.max(0, remaining - 1)) + 1)));
                try (var registered = cancellation == null ? null : cancellation.register(statement)) {
                    call.executing();
                    var rows = statement.executeQuery();
                    try (var closedRows = QueryCancellation.closing(cancellation, rows)) {
                        while (rows.next()) {
                            call.row();
                            metadataBudget(deadline, cancellation);
                            String name = rows.getString(1), type = rows.getString(2);
                            if (ambiguous == null || ambiguous.remove(name)) {
                                if (type == null || type.isBlank()) throw new SQLException("Doris 原生列类型缺失");
                                columns.put(name, type);
                            }
                        }
                    }
                }
            }
            call.success();
        }
        metadataBudget(deadline, cancellation);
        if (ambiguous != null && !ambiguous.isEmpty()) throw new SQLException("无法确认 Doris 原生列类型");
    }

    private static void checkEndpoint(String label, Map<String, String> columns, List<String> endpoints,
                                      Schema.Mapping vertex, Map<String, Map<String, String>> tables) {
        for (int index = 0; index < endpoints.size(); index++) {
            String endpoint = endpoints.get(index), key = vertex.ids().get(index);
            String path = label + (label.endsWith("Columns") ? "[" + index + "]" : "");
            String actual = column(path, columns, endpoint), expected = tables.get(vertex.source().key()).get(key);
            if (!comparableType(actual).equals(comparableType(expected)))
                throw new IllegalArgumentException(path
                        + " (" + endpoint + ") 的类型 " + actual
                        + " 与 " + vertex.source().key() + "." + key + " 的类型 " + expected + " 不一致（键分量 " + index + "）");
        }
    }

    /** DESC 可能省略整数显示宽度。字符串长度、DECIMAL 精度及整数类型均须保留。 */
    static String comparableType(String value) {
        return value.toLowerCase(Locale.ROOT).replace(" ", "")
                .replaceFirst("^(tinyint|smallint|int|integer|bigint|largeint)\\([0-9]+\\)$", "$1");
    }

    private static String column(String label, Map<String, String> columns, String name) {
        String type = columns.get(name);
        if (type == null) throw new IllegalArgumentException(label + " 找不到映射列 " + name);
        return type;
    }
}
