package org.ontograph.metadata;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 只检查投影读取权，不加载业务行，不跨请求缓存权限。 */
public final class SourceAccess {
    // 控制 Doris 单次 UNION 计划的分支数与投影长度，避免大模型生成超长语句。
    static final int MAX_BRANCHES = 32;
    private static final int MAX_PROBE_LENGTH = 65536;
    private static final int PROBE_TIMEOUT_SECONDS = 5;

    private SourceAccess() {}

    /** 一次检查合并同一张表的列，每批限定语句长度及分支数。 */
    public static void verify(Connection db, Schema schema, SourcePolicy policy) throws SQLException {
        policy.check(schema);
        if (!policy.multiDatabaseEnabled()) return;
        var catalogs = new LinkedHashSet<String>();
        var projections = new LinkedHashMap<SourceRef, Set<String>>();
        for (var mapping : Stream.concat(schema.vertices().values().stream(), schema.edges().values().stream()).toList()) {
            if (mapping.table() == null || mapping.table().isBlank()) continue;
            var source = mapping.source();
            if (catalogs.add(source.catalog())) {
                var scope = policy.allowed().stream().filter(s -> s.catalog().equals(source.catalog()))
                        .findFirst().orElseThrow(SourceFailure::denied);
                if (!catalogVisible(db, scope)) throw SourceFailure.denied();
            }
            var columns = projections.computeIfAbsent(source, unused -> new LinkedHashSet<>());
            columns.addAll(mapping.ids());
            columns.addAll(mapping.sources());
            columns.addAll(mapping.targets());
            columns.addAll(mapping.properties().values());
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_TIMEOUT_SECONDS);
        var branches = new ArrayList<String>();
        int size = 0;
        for (var item : projections.entrySet()) {
            var columns = item.getValue().stream().filter(value -> value != null && !value.isBlank())
                    .map(Schema::ident).collect(Collectors.joining(","));
            if (columns.isEmpty()) columns = "1";
            String sql = "SELECT 1 FROM (SELECT " + columns + " FROM " + item.getKey().sql()
                    + " LIMIT 0) AS probe" + branches.size();
            if (sql.length() > MAX_PROBE_LENGTH)
                throw new IllegalArgumentException("单表核权投影过长，请缩短物理名称或拆分映射");
            if (!branches.isEmpty() && (branches.size() == MAX_BRANCHES || size + sql.length() > MAX_PROBE_LENGTH)) {
                execute(db, String.join(" UNION ALL ", branches), deadline);
                branches.clear();
                size = 0;
            }
            branches.add(sql);
            size += sql.length();
        }
        if (!branches.isEmpty()) execute(db, String.join(" UNION ALL ", branches), deadline);
    }

    public static boolean schemaError(SQLException error) {
        var detail = String.valueOf(error.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return missing(error) || error.getErrorCode() == 1054 || detail.contains("unknown column")
                || detail.contains("cannot resolve") || detail.contains("cannot be resolved");
    }

    static boolean missing(SQLException error) {
        String message = String.valueOf(error.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return error.getErrorCode() == 1146 || error.getErrorCode() == 1049
                || message.contains("unknown table") || message.contains("unknown database")
                || message.contains("does not exist") || message.contains("doesn't exist");
    }

    /** 配置绑定数据管理侧核对过的 MySQL JDBC 对象；同名重建后必须重新核实 ID。 */
    static boolean catalogVisible(Connection db, SourcePolicy.Scope scope) throws SQLException {
        if (SourceRef.INTERNAL.equals(scope.catalog())) return true;
        try (var statement = db.createStatement()) {
            statement.setQueryTimeout(PROBE_TIMEOUT_SECONDS);
            try (var rows = statement.executeQuery("SHOW CATALOGS")) {
                while (rows.next()) {
                    if (!scope.catalog().equals(rows.getString("CatalogName"))) continue;
                    if (rows.getLong("CatalogId") != scope.catalogId()
                            || !"jdbc".equalsIgnoreCase(rows.getString("Type"))) throw SourceFailure.unsupported();
                    return true;
                }
                return false;
            }
        }
    }

    static void execute(Connection db, String sql, long deadline) throws SQLException {
        try (var statement = db.createStatement()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SQLTimeoutException("来源检查超时");
            statement.setQueryTimeout((int) Math.min(PROBE_TIMEOUT_SECONDS,
                    Math.max(1, TimeUnit.NANOSECONDS.toSeconds(remaining))));
            try (var rows = statement.executeQuery(sql)) {
                if (rows.next()) throw new SQLException("权限检查意外返回业务行");
            }
        }
    }
}
