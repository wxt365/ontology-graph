package org.ontograph.metadata.storage;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.storage.MetadataDatabase.Dialect;
import org.ontograph.metadata.storage.MetadataDatabase.GraphListing;

import static org.ontograph.metadata.storage.MetadataDatabase.digest;
import static org.ontograph.metadata.storage.MetadataDatabase.validateKey;

/** 文档点读、批读与目录分页共用事务持有的连接和剩余期限。 */
record MetadataDocumentQueries(MetadataDatabase database) {
    private static final int MAX_BYTES = MetadataSizeLimits.DOCUMENT_BYTES;

    boolean exists(String key) throws IOException {
        validateKey(key);
        return database.connection(db -> {
            try (var stmt = database.statement(db, "SELECT document_key FROM og_metadata_document WHERE document_key=?")) {
                stmt.setString(1, key);
                try (var rows = stmt.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    byte[] read(String key, int limit) throws IOException {
        validateKey(key);
        if (limit < 1 || limit > MAX_BYTES) throw new IllegalArgumentException("元数据读取上限不合法");
        return database.connection(db -> {
            try (var stmt = database.statement(db, "SELECT content_hash,payload FROM og_metadata_document WHERE document_key=?")) {
                stmt.setString(1, key);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next()) return null;
                    return payload(rows, 1, 2, limit);
                }
            }
        });
    }

    /**
     * 批量点读仍逐份核验摘要；调用方分小批提交，最坏正文总量不得超过8 MiB。
     */
    Map<String, byte[]> readAll(Collection<String> keys, int limit) throws IOException {
        Objects.requireNonNull(keys);
        if (limit < 1 || limit > MAX_BYTES || keys.size() > 128 || (long) keys.size() * limit > MAX_BYTES)
            throw new IllegalArgumentException("元数据批量读取预算不合法");
        var selected = new LinkedHashSet<>(keys);
        selected.forEach(MetadataDatabase::validateKey);
        if (selected.isEmpty()) return Map.of();
        return database.connection(db -> {
            String sql = "SELECT document_key,content_hash,payload FROM og_metadata_document WHERE document_key IN ("
                    + String.join(",", Collections.nCopies(selected.size(), "?")) + ")";
            try (var stmt = database.statement(db, sql)) {
                int index = 1;
                for (String key : selected) stmt.setString(index++, key);
                try (var rows = stmt.executeQuery()) {
                    var values = new LinkedHashMap<String, byte[]>();
                    while (rows.next()) {
                        String key = rows.getString(1);
                        if (!selected.contains(key) || values.containsKey(key))
                            throw new IOException("元数据批量读取返回非预期文档");
                        values.put(key, payload(rows, 2, 3, limit));
                    }
                    return Collections.unmodifiableMap(values);
                }
            }
        });
    }

    private static byte[] payload(ResultSet rows, int hashColumn, int valueColumn, int limit) throws SQLException, IOException {
        byte[] value;
        try (var input = rows.getBinaryStream(valueColumn)) {
            if (input == null) throw new IOException("元数据文档内容缺失");
            value = input.readNBytes(limit + 1);
        }
        MetadataSizeLimits.checkRead(value, limit, "元数据文档");
        if (!digest(value).equals(rows.getString(hashColumn))) throw new IOException("元数据文档摘要不一致");
        return value;
    }

    /**
     * 按图名索引选页；协调锁行不等于业务图，必须存在相应的当前文档。
     */
    List<String> graphNames(GraphListing listing, String after, int limit) throws IOException {
        Objects.requireNonNull(listing);
        if (after != null) MappingStore.validateGraph(after);
        if (limit < 1 || limit > 1025) throw new IllegalArgumentException("图名称分页上限不合法");
        String published = "EXISTS (SELECT 1 FROM og_metadata_document d WHERE d.document_key=concat(g.graph_name,'.json'))";
        String draft = "EXISTS (SELECT 1 FROM og_metadata_document d WHERE d.document_key=concat('.workbench/drafts/',g.graph_name,'.json'))";
        String dashboard = "EXISTS (SELECT 1 FROM og_metadata_document d WHERE d.document_key=concat('.workbench/dashboards/',g.graph_name,'.json'))";
        String match = database.dialect() == Dialect.POSTGRESQL ? "d.document_key ~ ?" : "REGEXP_LIKE(d.document_key, ?, 'c')";
        String boards = "EXISTS (SELECT 1 FROM og_metadata_document d WHERE d.graph_name=g.graph_name"
                + " AND d.document_key>concat('.workbench/boards/',g.graph_name,'/')"
                + " AND d.document_key<concat('.workbench/boards/',g.graph_name,'0') AND " + match + ")";
        String present = switch (listing) {
            case PUBLISHED -> published;
            case WORKBENCH -> draft + " OR " + dashboard + " OR " + boards;
            case BOARD_OWNERS -> dashboard + " OR " + boards;
        };
        return database.connection(db -> {
            // 图名序不同于带.json后缀的键序，例如a必须排在a-b之前。
            String sql = "SELECT g.graph_name FROM og_metadata_graph g WHERE g.graph_name>? AND (" + present + ") ORDER BY g.graph_name LIMIT ?";
            try (var stmt = database.statement(db, sql)) {
                int index = 1;
                stmt.setString(index++, after == null ? "" : after);
                if (listing != GraphListing.PUBLISHED)
                    stmt.setString(index++, "^[.]workbench/boards/[a-z][a-z0-9-]{0,63}/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}[.]json$");
                stmt.setInt(index, limit);
                try (var rows = stmt.executeQuery()) {
                    var names = new ArrayList<String>();
                    while (rows.next()) {
                        String name = rows.getString(1);
                        MappingStore.validateGraph(name);
                        names.add(name);
                    }
                    return List.copyOf(names);
                }
            }
        });
    }

    /**
     * UUID文件名长度固定，键序与UUID序一致；按主键范围取一页，避免虚拟目录全量聚合。
     */
    List<String> uuidKeys(String directory, String after, int limit) throws IOException {
        validateKey(directory);
        if (after != null && !after.equals("default")) org.ontograph.metadata.SchemaPublication.validateId(after);
        if (limit < 1 || limit > 101) throw new IllegalArgumentException("UUID目录分页上限不合法");
        String prefix = directory + "/";
        String pattern = "^" + directory.replace(".", "[.]")
                + "/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}[.]json$";
        return database.connection(db -> {
            String match = database.dialect() == Dialect.POSTGRESQL ? "document_key ~ ?" : "REGEXP_LIKE(document_key, ?, 'c')";
            String sql = "SELECT document_key FROM og_metadata_document WHERE document_key>? AND document_key<? AND "
                    + match + " ORDER BY document_key LIMIT ?";
            try (var stmt = database.statement(db, sql)) {
                stmt.setString(1, prefix + (after == null ? "" : after + ".json"));
                stmt.setString(2, directory + "0");
                stmt.setString(3, pattern);
                stmt.setInt(4, limit);
                try (var rows = stmt.executeQuery()) {
                    var keys = new ArrayList<String>();
                    while (rows.next()) keys.add(rows.getString(1));
                    return List.copyOf(keys);
                }
            }
        });
    }

    /**
     * 分页列举一层名称，不读取文档正文；虚拟目录也参与返回。
     */
    List<String> children(String directory, String after, int limit) throws IOException {
        if (!directory.isEmpty()) validateKey(directory);
        if (limit < 1 || limit > 4096) throw new IllegalArgumentException("元数据目录分页上限不合法");
        String prefix = directory.isEmpty() ? "" : directory + "/";
        String child = database.dialect() == Dialect.POSTGRESQL ? "split_part(substring(document_key from " + (prefix.length() + 1) + "),'/',1)"
                : "substring_index(substring(document_key," + (prefix.length() + 1) + "),'/',1)";
        return database.connection(db -> {
            String sql = "SELECT child FROM (SELECT DISTINCT " + child + " AS child FROM og_metadata_document WHERE document_key>=? AND document_key<?) names WHERE child>? ORDER BY child LIMIT ?";
            try (var stmt = database.statement(db, sql)) {
                stmt.setString(1, prefix);
                stmt.setString(2, prefix.isEmpty() ? "~" : directory + "0");
                stmt.setString(3, after == null ? "" : after);
                stmt.setInt(4, limit);
                try (var rows = stmt.executeQuery()) {
                    var result = new ArrayList<String>();
                    while (rows.next()) result.add(rows.getString(1));
                    return List.copyOf(result);
                }
            }
        });
    }
}
