package org.ontograph.metadata;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 仅暴露当前 Doris 数据库的表列元数据；用户输入始终作为值绑定。
 */
public final class DorisCatalog {
    private DorisCatalog() {
    }

    public record Table(String name, String type) {
    }

    public record Column(String name, String type, boolean nullable, String key, String description) {
    }

    public static void validateSearch(String search, int limit) {
        if (search == null || search.length() > 256 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("表名前缀最长 256 字符，limit 必须在 1 到 100 之间");
    }

    public static void validateTable(String table) {
        if (table == null || table.isBlank() || table.length() > 256)
            throw new IllegalArgumentException("表名必须为 1～256 字符");
    }

    public static List<Table> tables(Connection db, String search, int limit) throws SQLException {
        String prefix = search.replace("=", "==").replace("%", "=%").replace("_", "=_") + "%";
        try (var statement = db.prepareStatement("SELECT TABLE_NAME,TABLE_TYPE FROM information_schema.tables "
                + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME LIKE ? ESCAPE '=' ORDER BY TABLE_NAME LIMIT ?")) {
            statement.setQueryTimeout(5);
            statement.setString(1, prefix);
            statement.setInt(2, limit);
            var values = new ArrayList<Table>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) values.add(new Table(rows.getString(1), rows.getString(2)));
            }
            return List.copyOf(values);
        }
    }

    public static List<Column> columns(Connection db, String table) throws SQLException {
        try (var statement = db.prepareStatement("SELECT COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,COLUMN_KEY,COLUMN_COMMENT "
                + "FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION LIMIT 1025")) {
            statement.setQueryTimeout(5);
            statement.setString(1, table);
            var values = new ArrayList<Column>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (values.size() == 1024)
                        throw new IllegalArgumentException("源表超过 1024 列，请使用视图缩小映射范围");
                    values.add(new Column(rows.getString(1), rows.getString(2), "YES".equals(rows.getString(3)), rows.getString(4), rows.getString(5)));
                }
            }
            return List.copyOf(values);
        }
    }
}
