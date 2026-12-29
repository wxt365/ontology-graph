package org.ontograph.metadata;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 按当前服务身份发现可读来源。分页仅携带上次名称，不保存表或授权结果。 */
public final class SourceDirectory {
    private static final int BATCH = 128;
    // 外部 SHOW 不支持按游标分页，限制一次目录观察的规模，达到上限要求缩小范围。
    private static final int MAX_EXTERNAL_ENTRIES = 10000;
    private final SourcePolicy policy;
    private final Connection db;
    private final String identity;
    private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

    public record Name(String name) {}
    public record Page<T>(List<T> items, String nextCursor) {}

    public SourceDirectory(SourcePolicy policy, Connection db) throws SQLException {
        this.policy = policy;
        this.db = db;
        identity = db.getMetaData().getUserName();
    }

    public Page<Name> catalogs(String search, int limit, String cursor) throws SQLException {
        DorisCatalog.validateSearch(search, limit);
        String context = context("catalogs", "", "", search);
        var after = after(context, cursor);
        var result = new ArrayList<Name>();
        for (var scope : policy.allowed().stream().sorted(Comparator.comparing(SourcePolicy.Scope::catalog)).toList()) {
            String name = scope.catalog();
            if (name.compareTo(after) <= 0 || !name.startsWith(search)) continue;
            if (!SourceAccess.catalogVisible(db, scope) || readableDatabases(name, "", 1, null).items().isEmpty()) continue;
            if (result.size() == limit) return new Page<>(result, next(context, result.getLast().name()));
            result.add(new Name(name));
        }
        return new Page<>(result, null);
    }

    public Page<Name> databases(String catalog, String search, int limit, String cursor) throws SQLException {
        policy.checkCatalog(catalog);
        DorisCatalog.validateSearch(search, limit);
        checkVisible(catalog);
        return readableDatabases(catalog, search, limit, cursor);
    }

    private Page<Name> readableDatabases(String catalog, String search, int limit, String cursor)
            throws SQLException {
        String context = context("databases", catalog, "", search);
        String after = after(context, cursor);
        var result = new ArrayList<Name>();
        while (true) {
            var batch = candidates(catalog, null, search, after);
            for (var entry : batch) {
                String name = entry.name();
                after = name;
                if (!policy.allows(catalog, name) || !name.startsWith(search)) continue;
                if (readableTables(catalog, name, "", 1, null).items().isEmpty()) continue;
                if (result.size() == limit) return new Page<>(result, next(context, result.getLast().name()));
                result.add(new Name(name));
            }
            if (batch.size() < BATCH || !SourceRef.INTERNAL.equals(catalog)) return new Page<>(result, null);
        }
    }

    public Page<DorisCatalog.Table> tables(String catalog, String database, String search,
                                            int limit, String cursor) throws SQLException {
        policy.check(catalog, database);
        DorisCatalog.validateSearch(search, limit);
        checkVisible(catalog);
        return readableTables(catalog, database, search, limit, cursor);
    }

    private Page<DorisCatalog.Table> readableTables(String catalog, String database, String search,
                                                   int limit, String cursor) throws SQLException {
        String context = context("tables", catalog, database, search);
        String after = after(context, cursor);
        var result = new ArrayList<DorisCatalog.Table>();
        while (true) {
            var batch = candidates(catalog, database, search, after);
            var eligible = batch.stream().filter(table -> table.name().startsWith(search)
                    && table.name().matches("[A-Za-z_][A-Za-z_0-9]*")).toList();
            for (int i = 0; i < eligible.size(); i += SourceAccess.MAX_BRANCHES) {
                var group = eligible.subList(i, Math.min(eligible.size(), i + SourceAccess.MAX_BRANCHES));
                collectReadable(catalog, database, group, result);
                if (result.size() > limit)
                    return new Page<>(List.copyOf(result.subList(0, limit)), next(context, result.get(limit - 1).name()));
            }
            if (batch.size() < BATCH || !SourceRef.INTERNAL.equals(catalog)) return new Page<>(result, null);
            after = batch.getLast().name();
        }
    }

    /** 只在一批中包含失权或已删除的表时拆分，不吞掉超时和 Doris 故障。 */
    private void collectReadable(String catalog, String database, List<DorisCatalog.Table> batch,
                                 List<DorisCatalog.Table> result) throws SQLException {
        var branches = new ArrayList<String>();
        for (var table : batch) {
            var ref = new SourceRef(catalog, database, table.name());
            branches.add("SELECT 1 FROM (SELECT 1 FROM " + ref.sql() + " LIMIT 0) AS probe" + branches.size());
        }
        try {
            SourceAccess.execute(db, String.join(" UNION ALL ", branches), deadline);
            result.addAll(batch);
        } catch (SQLException error) {
            if (!SourceFailure.denied(error) && !SourceAccess.missing(error)) throw error;
            int middle = batch.size() / 2;
            if (middle == 0) return;
            collectReadable(catalog, database, batch.subList(0, middle), result);
            collectReadable(catalog, database, batch.subList(middle, batch.size()), result);
        }
    }

    /** 显式选择 Catalog 自己的 information_schema，不能只过滤当前目录的 TABLE_CATALOG。 */
    private List<DorisCatalog.Table> candidates(String catalog, String database, String search,
                                               String after) throws SQLException {
        if (!SourceRef.INTERNAL.equals(catalog)) return external(catalog, database, search, after);
        String metadata = Schema.ident(catalog) + ".information_schema.";
        String sql = database == null
                ? "SELECT SCHEMA_NAME, CATALOG_NAME FROM " + metadata + "schemata WHERE CATALOG_NAME = ? "
                  + "AND SCHEMA_NAME > ? AND SCHEMA_NAME LIKE ? ESCAPE '=' ORDER BY SCHEMA_NAME"
                : "SELECT TABLE_NAME, TABLE_TYPE FROM " + metadata + "tables WHERE TABLE_CATALOG = ? "
                  + "AND TABLE_SCHEMA = ? AND TABLE_NAME > ? AND TABLE_NAME LIKE ? ESCAPE '=' ORDER BY TABLE_NAME";
        try (var stmt = db.prepareStatement(sql + " LIMIT " + BATCH)) {
            stmt.setQueryTimeout(timeout());
            int index = 1;
            stmt.setString(index++, catalog);
            if (database != null) stmt.setString(index++, database);
            stmt.setString(index++, after);
            stmt.setString(index, search.replace("=", "==").replace("%", "=%").replace("_", "=_") + "%");
            var result = new ArrayList<DorisCatalog.Table>();
            try (var rows = stmt.executeQuery()) {
                while (rows.next()) result.add(new DorisCatalog.Table(rows.getString(1), rows.getString(2)));
            }
            return result;
        }
    }

    /** 外部只读账号可以列出授权的对象，但可能无权 SELECT 外部 information_schema。 */
    private List<DorisCatalog.Table> external(String catalog, String database, String search, String after)
            throws SQLException {
        String sql = database == null ? "SHOW DATABASES FROM " + Schema.ident(catalog)
                : "SHOW FULL TABLES FROM " + Schema.ident(catalog) + "." + Schema.ident(database);
        // 仅把标识符形式的前缀下推；最终仍按字面 startsWith 复核。
        if (search.matches("[A-Za-z0-9_]+")) sql += " LIKE '" + search + "%'";
        var result = new ArrayList<DorisCatalog.Table>();
        try (var stmt = db.createStatement()) {
            stmt.setQueryTimeout(timeout());
            stmt.setMaxRows(MAX_EXTERNAL_ENTRIES + 1);
            try (var rows = stmt.executeQuery(sql)) {
                int count = 0;
                while (rows.next()) {
                    if (++count > MAX_EXTERNAL_ENTRIES)
                        throw new IllegalArgumentException("外部目录过大，请缩小名称前缀");
                    String name = rows.getString(1);
                    if (name.startsWith(search) && name.compareTo(after) > 0)
                        result.add(new DorisCatalog.Table(name, database == null ? catalog : rows.getString(2)));
                }
            }
        }
        result.sort(Comparator.comparing(DorisCatalog.Table::name));
        return result;
    }

    private void externalColumns(SourceRef source, List<DorisCatalog.Column> values) throws SQLException {
        try (var stmt = db.createStatement()) {
            stmt.setQueryTimeout(timeout());
            stmt.setMaxRows(1025);
            try (var rows = stmt.executeQuery("SHOW FULL COLUMNS FROM " + source.sql())) {
                while (rows.next()) {
                    if (values.size() >= 1024) throw new IllegalArgumentException("源表超过 1024 列，请使用视图");
                    values.add(new DorisCatalog.Column(rows.getString("Field"), rows.getString("Type"),
                            "YES".equalsIgnoreCase(rows.getString("Null")), rows.getString("Key"), rows.getString("Comment")));
                }
            }
        }
    }

    public List<DorisCatalog.Column> columns(SourceRef source) throws SQLException {
        policy.check(source.catalog(), source.database());
        checkVisible(source.catalog());
        var values = new ArrayList<DorisCatalog.Column>();
        if (!SourceRef.INTERNAL.equals(source.catalog())) {
            try {
                externalColumns(source, values);
            } catch (SQLException error) {
                if (!SourceFailure.denied(error) && SourceAccess.missing(error))
                    throw new IllegalArgumentException("来源表或视图不存在");
                throw error;
            }
        } else {
            String sql = "SELECT COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,COLUMN_KEY,COLUMN_COMMENT FROM "
                    + Schema.ident(source.catalog()) + ".information_schema.columns "
                    + "WHERE TABLE_CATALOG=? AND TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION LIMIT 1025";
            try (var stmt = db.prepareStatement(sql)) {
                stmt.setQueryTimeout(timeout());
                stmt.setString(1, source.catalog());
                stmt.setString(2, source.database());
                stmt.setString(3, source.table());
                try (var rows = stmt.executeQuery()) {
                    while (rows.next()) {
                        if (values.size() >= 1024) throw new IllegalArgumentException("源表超过 1024 列，请使用视图");
                        values.add(new DorisCatalog.Column(rows.getString(1), rows.getString(2), "YES".equals(rows.getString(3)),
                                rows.getString(4), rows.getString(5)));
                    }
                }
            }
        }
        // 列级授权不完整时不对外返回未获准的列。
        var columns = values.stream().map(DorisCatalog.Column::name)
                .filter(name -> name.matches("[A-Za-z_][A-Za-z_0-9]*")).map(Schema::ident).toList();
        try {
            SourceAccess.execute(db, "SELECT " + (columns.isEmpty() ? "1" : String.join(",", columns))
                    + " FROM " + source.sql() + " LIMIT 0", deadline);
        } catch (SQLException error) {
            if (SourceFailure.denied(error)) throw SourceFailure.denied();
            if (SourceAccess.missing(error)) throw new IllegalArgumentException("来源表或视图不存在");
            throw error;
        }
        if (values.isEmpty()) throw SourceFailure.denied();
        if (columns.size() != values.size())
            throw new IllegalArgumentException("列名含不支持的字符，请通过视图提供字母、数字或下划线列名");
        return values;
    }

    private void checkVisible(String catalog) throws SQLException {
        var scope = policy.allowed().stream().filter(item -> item.catalog().equals(catalog))
                .findFirst().orElseThrow(SourceFailure::denied);
        if (!SourceAccess.catalogVisible(db, scope)) throw SourceFailure.denied();
    }

    private int timeout() throws SQLTimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new SQLTimeoutException("目录读取超时");
        return (int) Math.min(5, Math.max(1, TimeUnit.NANOSECONDS.toSeconds(remaining)));
    }

    // 游标只确定排序起点，不是授权凭据。所有续页均按同一服务账号重新查验权限。
    private String context(String level, String catalog, String database, String search) {
        return UUID.nameUUIDFromBytes((identity + "|" + policy + "|" + level + "|" + catalog + "|" + database + "|" + search)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String next(String context, String name) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((context + ":" + name)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static String after(String context, String cursor) {
        if (cursor == null) return "";
        if (cursor.length() > 1024) throw new IllegalArgumentException("目录游标过长");
        String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        if (!raw.startsWith(context + ":")) throw new IllegalArgumentException("目录游标与筛选条件不匹配");
        String name = raw.substring(context.length() + 1);
        Schema.ident(name);
        return name;
    }
}
