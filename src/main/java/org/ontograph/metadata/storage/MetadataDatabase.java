package org.ontograph.metadata.storage;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;
import javax.sql.DataSource;

import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;

/**
 * 共享元数据的事务边界，保存映射和工作台文档的原始字节及摘要。
 * 不是Doris业务连接；图行锁协调跨实例写入，事务提交失联时不自动重放。
 */

/**
 * 共享元数据的事务边界。文档保留原始字节，图行锁协调同图及跨图引用写入。
 */
public final class MetadataDatabase {
    public enum Dialect {POSTGRESQL, MYSQL}

    public enum GraphListing {PUBLISHED, WORKBENCH, BOARD_OWNERS}

    @FunctionalInterface
    public interface Work<T> {
        T run() throws IOException, SQLException;
    }

    @FunctionalInterface
    public interface IoWork<T> {
        T run() throws IOException;
    }

    private static final int MAX_BYTES = MetadataSizeLimits.DOCUMENT_BYTES;
    private final DataSource source;
    private final Dialect dialect;
    private final int timeoutSeconds;
    private final ThreadLocal<Transaction> active = new ThreadLocal<>();

    private static final class Transaction {
        final Connection connection;
        final Set<String> graphs;
        final long deadline;
        boolean rollbackOnly;

        Transaction(Connection connection, Set<String> graphs, long deadline) {
            this.connection = connection;
            this.graphs = graphs;
            this.deadline = deadline;
        }
    }

    public MetadataDatabase(DataSource source, Dialect dialect, int timeoutSeconds) {
        this.source = Objects.requireNonNull(source);
        this.dialect = Objects.requireNonNull(dialect);
        if (timeoutSeconds < 1 || timeoutSeconds > 60) throw new IllegalArgumentException("元数据超时必须为1到60秒");
        this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * 只验证已部署的结构；启动不自动变更表或把文件数据迁入共享库。
     */
    public void verify() {
        try (var db = source.getConnection()) {
            String product = db.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
            if (dialect == Dialect.POSTGRESQL && !product.contains("postgresql")
                    || dialect == Dialect.MYSQL && !product.contains("mysql"))
                throw new IllegalArgumentException("元数据库类型与配置不一致");
            MetadataReaderFloor.read(this, db, false);
            try (var stmt = statement(db, "SELECT frozen_token FROM og_metadata_maintenance WHERE singleton_id=1"); var rows = stmt.executeQuery()) {
                if (!rows.next() || rows.next()) throw new IllegalStateException("元数据维护闸门缺失");
            }
            try (var stmt = statement(db, "SELECT g.graph_name,d.document_key,d.content_hash,d.payload FROM og_metadata_graph g LEFT JOIN og_metadata_document d ON d.graph_name=g.graph_name WHERE 1=0"); var ignored = stmt.executeQuery()) {
                // 版本标记本身不足以证明必需的表列可读；仅验证结构，不扫描正文。
            }
            if (dialect == Dialect.MYSQL)
                try (var stmt = statement(db, "SELECT @@version_comment"); var rows = stmt.executeQuery()) {
                    if (!rows.next() || rows.getString(1).toLowerCase(Locale.ROOT).contains("doris"))
                        throw new IllegalArgumentException("元数据库不能使用Doris，须配置独立MySQL");
                }
        } catch (SQLException error) {
            throw failure(error);
        }
    }

    /**
     * 先排序并锁定完整图集合；嵌套事务只能复用已声明的图锁，不能临时追加锁。
     */

    public <T> T transaction(Collection<String> graphs, Work<T> work) throws IOException, SQLException {
        var ordered = new TreeSet<>(Objects.requireNonNull(graphs));
        if (ordered.isEmpty() || ordered.size() > 1024)
            throw new IllegalArgumentException("元数据事务须锁定1到1024张图");
        ordered.forEach(MappingStore::validateGraph);
        return transact(ordered, work);
    }

    // 集群登记由专用表的行锁及唯一约束协调，不占用业务图锁。
    <T> T clusterTransaction(SqlRead<T> action) throws IOException {
        try {
            return transact(new TreeSet<>(), () -> action.run(active.get().connection));
        } catch (SQLException error) {
            throw failure(error);
        }
    }

    private <T> T transact(SortedSet<String> ordered, Work<T> work) throws IOException, SQLException {
        return transact(ordered, null, work);
    }

    private <T> T transact(SortedSet<String> ordered, String maintenanceToken, Work<T> work) throws IOException, SQLException {
        var parent = active.get();
        if (parent != null) {
            if (!parent.graphs.containsAll(ordered)) throw new IllegalStateException("嵌套元数据事务不能扩展图锁集合");
            try {
                return work.run();
            } catch (IOException | SQLException | RuntimeException | Error error) {
                parent.rollbackOnly = true;
                throw error;
            }
        }
        try (var db = source.getConnection()) {
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            db.setAutoCommit(false);
            try {
                var tx = new Transaction(db, Collections.unmodifiableSet(ordered), System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(timeoutSeconds));
                active.set(tx);
                configureTimeouts(db);
                if (!ordered.isEmpty()) checkGate(db, maintenanceToken, false);
                // 创建和加锁均按同一顺序，避免首次创建和跨图看板相互倒序等待。
                for (String graph : ordered) {
                    String insert = dialect == Dialect.POSTGRESQL
                            ? "INSERT INTO og_metadata_graph(graph_name) VALUES (?) ON CONFLICT DO NOTHING"
                            : "INSERT INTO og_metadata_graph(graph_name) VALUES (?) ON DUPLICATE KEY UPDATE graph_name=graph_name";
                    try (var stmt = statement(db, insert)) {
                        stmt.setString(1, graph);
                        stmt.executeUpdate();
                    }
                    try (var stmt = statement(db, "SELECT graph_name FROM og_metadata_graph WHERE graph_name=? FOR UPDATE")) {
                        stmt.setString(1, graph);
                        try (var rows = stmt.executeQuery()) {
                            if (!rows.next()) throw new SQLException("图协调行缺失");
                        }
                    }
                }
                T result = work.run();
                if (tx.rollbackOnly) throw new IOException("嵌套元数据操作失败，整个事务已回滚");
                remainingSeconds();
                // 不重试提交。连接中断可能发生在服务端提交之后，调用方按原标识核实结果。
                db.commit();
                return result;
            } catch (IOException | SQLException | RuntimeException | Error error) {
                try {
                    db.rollback();
                } catch (SQLException rollback) {
                    error.addSuppressed(rollback);
                }
                if (error instanceof SQLException sql) throw failure(sql);
                throw error;
            } finally {
                active.remove();
            }
        } catch (SQLException error) {
            throw failure(error);
        }
    }

    public <T> T transactionIo(Collection<String> graphs, IoWork<T> work) throws IOException {
        try {
            return transaction(graphs, work::run);
        } catch (SQLException error) {
            throw failure(error);
        }
    }

    public boolean inTransaction() {
        return active.get() != null;
    }

    /**
     * 版本2保持兼容；版本3必须能够读取全部持久要求，不把未知能力降级为空集合。
     */
    public MetadataReaderFloor.Status readerFloor() throws IOException {
        return connection(db -> MetadataReaderFloor.read(this, db, false));
    }

    public MetadataReaderFloor.Enabled enableReaderFloor(String token, String capability) throws IOException {
        MetadataMaintenance.validateToken(token);
        MetadataReaderFloor.validateCapability(capability);
        if (inTransaction()) throw new IllegalStateException("读取门槛启用不能嵌入其他元数据事务");
        return clusterTransaction(db -> {
            checkGate(db, token, true);
            return MetadataReaderFloor.enable(this, db, capability);
        });
    }

    public MetadataMaintenance.Status maintenanceStatus() throws IOException {
        return connection(db -> gate(db, false, false));
    }

    public MetadataMaintenance.Status freeze(String token) throws IOException {
        MetadataMaintenance.validateToken(token);
        return clusterTransaction(db -> {
            var status = gate(db, true, true);
            if (status.frozen() && !token.equals(status.token()))
                throw new IllegalStateException("元数据库已由其他维护标识冻结");
            try (var stmt = statement(db, "UPDATE og_metadata_maintenance SET frozen_token=? WHERE singleton_id=1")) {
                stmt.setString(1, token);
                stmt.executeUpdate();
            }
            return new MetadataMaintenance.Status(true, token);
        });
    }

    public MetadataMaintenance.Status thaw(String token) throws IOException {
        return clusterTransaction(db -> {
            MetadataMaintenance.requireFrozen(gate(db, true, true), token);
            try (var stmt = statement(db, "UPDATE og_metadata_maintenance SET frozen_token=NULL WHERE singleton_id=1")) {
                stmt.executeUpdate();
            }
            return new MetadataMaintenance.Status(false, null);
        });
    }

    private MetadataMaintenance.Status gate(Connection db, boolean locking, boolean exclusive) throws SQLException {
        String sql = "SELECT frozen_token FROM og_metadata_maintenance WHERE singleton_id=1" + (locking ? (exclusive ? " FOR UPDATE" : " FOR SHARE") : "");
        try (var stmt = statement(db, sql); var rows = stmt.executeQuery()) {
            if (!rows.next()) throw new SQLException("元数据维护闸门缺失");
            String token = rows.getString(1);
            if (token != null) MetadataMaintenance.validateToken(token);
            return new MetadataMaintenance.Status(token != null, token);
        }
    }

    private void checkGate(Connection db, String token, boolean exclusive) throws SQLException {
        var status = gate(db, true, exclusive);
        if (token == null) {
            if (status.frozen()) throw MetadataMaintenance.frozen();
        } else MetadataMaintenance.requireFrozen(status, token);
    }

    /**
     * 仅在冻结窗口读取业务文档，不导出成员租约、执行归属或任何进程私有状态。
     */
    public SortedMap<String, byte[]> snapshot(String token) throws IOException {
        return clusterTransaction(db -> {
            checkGate(db, token, false);
            return snapshotRows(db);
        });
    }

    private SortedMap<String, byte[]> snapshotRows(Connection db) throws SQLException, IOException {
        var result = new TreeMap<String, byte[]>();
        long total = 0;
        try (var stmt = statement(db, "SELECT document_key,graph_name,content_hash,payload FROM og_metadata_document ORDER BY document_key"); var rows = stmt.executeQuery()) {
            while (rows.next()) {
                String key = rows.getString(1);
                validateKey(key);
                if (!MetadataDocuments.graphKey(key).equals(rows.getString(2)))
                    throw new IOException("迁移文档所属图不一致");
                byte[] value;
                try (var input = rows.getBinaryStream(4)) {
                    if (input == null) throw new IOException("迁移文档正文缺失");
                    value = input.readNBytes(MAX_BYTES + 1);
                }
                MetadataSizeLimits.checkRead(value, MAX_BYTES, "迁移文档");
                if (!digest(value).equals(rows.getString(3))) throw new IOException("迁移文档摘要不一致");
                total += value.length;
                if (result.size() >= MetadataSizeLimits.SNAPSHOT_DOCUMENTS || total > MetadataSizeLimits.SNAPSHOT_TOTAL_BYTES)
                    throw new IOException("迁移快照超过预算：文档上限=" + MetadataSizeLimits.SNAPSHOT_DOCUMENTS
                            + "，总字节上限=" + MetadataSizeLimits.SNAPSHOT_TOTAL_BYTES);
                result.put(key, value);
            }
        }
        return result;
    }

    /**
     * 全部业务文档原子导入；重跑只接受同标识同字节，绝不覆盖目标冲突内容。
     */
    public void importSnapshot(String token, SortedMap<String, byte[]> documents) throws IOException {
        var graphs = new TreeSet<String>();
        documents.keySet().forEach(key -> graphs.add(MetadataDocuments.graphKey(key)));
        if (graphs.size() > 1024) throw new IllegalArgumentException("迁移最多1024张图");
        try {
            transact(graphs, token, () -> {
                checkGate(active.get().connection, token, true);
                var previous = snapshotRows(active.get().connection);
                for (var entry : previous.entrySet())
                    if (!Arrays.equals(entry.getValue(), documents.get(entry.getKey())))
                        throw new IOException("目标含额外或冲突文档：" + entry.getKey());
                for (var entry : documents.entrySet())
                    write(MetadataDocuments.graphKey(entry.getKey()), entry.getKey(), entry.getValue());
                return null;
            });
        } catch (SQLException error) {
            throw failure(error);
        }
    }

    /**
     * 冻结窗口内比较并替换既有文档。只接受完整原状态或完整结果，拒绝部分结果及其他写入。
     * 先独占维护闸门，再读正文；冻结/解冻、导入及正常写事务因此不能在校验和提交之间穿插。
     */
    boolean replaceFrozenSnapshot(String token, SortedMap<String, byte[]> original,
                                  SortedMap<String, byte[]> replacement) throws IOException {
        MetadataMaintenance.validateToken(token);
        if (inTransaction()) throw new IllegalStateException("到期应用不能嵌入其他元数据事务");
        if (!original.keySet().equals(replacement.keySet())) throw new IOException("到期应用不能增删文档");
        return clusterTransaction(db -> {
            checkGate(db, token, true);
            var current = snapshotRows(db);
            if (sameSnapshot(replacement, current)) return true;
            MetadataSnapshots.compare(original, current);
            for (var entry : replacement.entrySet()) {
                String key = entry.getKey();
                byte[] value = entry.getValue();
                if (Arrays.equals(original.get(key), value)) continue;
                // 高层已重算计划并验证完整引用；此处仅更新获准变化的既有历史，绝不进行UPSERT。
                try (var stmt = statement(db,
                        "UPDATE og_metadata_document SET content_hash=?,payload=? "
                                + "WHERE document_key=? AND graph_name=? AND content_hash=?")) {
                    stmt.setString(1, digest(value));
                    stmt.setBytes(2, value);
                    stmt.setString(3, key);
                    stmt.setString(4, MetadataDocuments.graphKey(key));
                    stmt.setString(5, digest(original.get(key)));
                    if (stmt.executeUpdate() != 1) throw new IOException("到期应用的目标文档已变化");
                }
            }
            MetadataSnapshots.compare(replacement, snapshotRows(db));
            return false;
        });
    }

    private static boolean sameSnapshot(SortedMap<String, byte[]> expected, SortedMap<String, byte[]> actual) {
        return expected.keySet().equals(actual.keySet())
                && expected.entrySet().stream().allMatch(entry -> Arrays.equals(entry.getValue(), actual.get(entry.getKey())));
    }

    public boolean exists(String key) throws IOException {
        validateKey(key);
        return connection(db -> {
            try (var stmt = statement(db, "SELECT document_key FROM og_metadata_document WHERE document_key=?")) {
                stmt.setString(1, key);
                try (var rows = stmt.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    public byte[] read(String key, int limit) throws IOException {
        validateKey(key);
        if (limit < 1 || limit > MAX_BYTES) throw new IllegalArgumentException("元数据读取上限不合法");
        return connection(db -> {
            try (var stmt = statement(db, "SELECT content_hash,payload FROM og_metadata_document WHERE document_key=?")) {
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
    public Map<String, byte[]> readAll(Collection<String> keys, int limit) throws IOException {
        Objects.requireNonNull(keys);
        if (limit < 1 || limit > MAX_BYTES || keys.size() > 128 || (long) keys.size() * limit > MAX_BYTES)
            throw new IllegalArgumentException("元数据批量读取预算不合法");
        var selected = new LinkedHashSet<>(keys);
        selected.forEach(MetadataDatabase::validateKey);
        if (selected.isEmpty()) return Map.of();
        return connection(db -> {
            String sql = "SELECT document_key,content_hash,payload FROM og_metadata_document WHERE document_key IN ("
                    + String.join(",", Collections.nCopies(selected.size(), "?")) + ")";
            try (var stmt = statement(db, sql)) {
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
    public List<String> graphNames(GraphListing listing, String after, int limit) throws IOException {
        Objects.requireNonNull(listing);
        if (after != null) MappingStore.validateGraph(after);
        if (limit < 1 || limit > 1025) throw new IllegalArgumentException("图名称分页上限不合法");
        String published = "EXISTS (SELECT 1 FROM og_metadata_document d WHERE d.document_key=concat(g.graph_name,'.json'))";
        String draft = "EXISTS (SELECT 1 FROM og_metadata_document d WHERE d.document_key=concat('.workbench/drafts/',g.graph_name,'.json'))";
        String dashboard = "EXISTS (SELECT 1 FROM og_metadata_document d WHERE d.document_key=concat('.workbench/dashboards/',g.graph_name,'.json'))";
        String match = dialect == Dialect.POSTGRESQL ? "d.document_key ~ ?" : "REGEXP_LIKE(d.document_key, ?, 'c')";
        String boards = "EXISTS (SELECT 1 FROM og_metadata_document d WHERE d.graph_name=g.graph_name"
                + " AND d.document_key>concat('.workbench/boards/',g.graph_name,'/')"
                + " AND d.document_key<concat('.workbench/boards/',g.graph_name,'0') AND " + match + ")";
        String present = switch (listing) {
            case PUBLISHED -> published;
            case WORKBENCH -> draft + " OR " + dashboard + " OR " + boards;
            case BOARD_OWNERS -> dashboard + " OR " + boards;
        };
        return connection(db -> {
            // 图名序不同于带.json后缀的键序，例如a必须排在a-b之前。
            String sql = "SELECT g.graph_name FROM og_metadata_graph g WHERE g.graph_name>? AND (" + present + ") ORDER BY g.graph_name LIMIT ?";
            try (var stmt = statement(db, sql)) {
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
    public List<String> uuidKeys(String directory, String after, int limit) throws IOException {
        validateKey(directory);
        if (after != null && !after.equals("default")) org.ontograph.metadata.SchemaPublication.validateId(after);
        if (limit < 1 || limit > 101) throw new IllegalArgumentException("UUID目录分页上限不合法");
        String prefix = directory + "/";
        String pattern = "^" + directory.replace(".", "[.]")
                + "/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}[.]json$";
        return connection(db -> {
            String match = dialect == Dialect.POSTGRESQL ? "document_key ~ ?" : "REGEXP_LIKE(document_key, ?, 'c')";
            String sql = "SELECT document_key FROM og_metadata_document WHERE document_key>? AND document_key<? AND "
                    + match + " ORDER BY document_key LIMIT ?";
            try (var stmt = statement(db, sql)) {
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

    public void write(String graph, String key, byte[] value) throws IOException {
        MappingStore.validateGraph(graph);
        validateKey(key);
        Objects.requireNonNull(value);
        if (!graph.equals(MetadataDocuments.graphKey(key))) throw new IllegalArgumentException("文档键与所属图不一致");
        if (value.length > MAX_BYTES) throw new IllegalArgumentException(MetadataSizeLimits.exceeded("元数据文档", MAX_BYTES, value.length));
        var tx = active.get();
        if (tx == null || !tx.graphs.contains(graph)) throw new IllegalStateException("元数据写入必须持有所属图事务锁");
        try {
            // 先核对归属；文档键不能被另一张图重用。
            try (var stmt = statement(tx.connection, "SELECT graph_name FROM og_metadata_document WHERE document_key=?")) {
                stmt.setString(1, key);
                try (var rows = stmt.executeQuery()) {
                    if (rows.next() && !graph.equals(rows.getString(1)))
                        throw new IOException("元数据文档所属图不一致");
                }
            }
            String sql = dialect == Dialect.POSTGRESQL
                    ? "INSERT INTO og_metadata_document(document_key,graph_name,content_hash,payload) VALUES (?,?,?,?) ON CONFLICT(document_key) DO UPDATE SET content_hash=EXCLUDED.content_hash,payload=EXCLUDED.payload"
                    : "INSERT INTO og_metadata_document(document_key,graph_name,content_hash,payload) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE content_hash=VALUES(content_hash),payload=VALUES(payload)";
            try (var stmt = statement(tx.connection, sql)) {
                stmt.setString(1, key);
                stmt.setString(2, graph);
                stmt.setString(3, digest(value));
                stmt.setBytes(4, value);
                stmt.executeUpdate();
            }
        } catch (SQLException error) {
            tx.rollbackOnly = true;
            throw failure(error);
        }
    }

    /**
     * 分页列举一层名称，不读取文档正文；虚拟目录也参与返回。
     */
    public List<String> children(String directory, String after, int limit) throws IOException {
        if (!directory.isEmpty()) validateKey(directory);
        if (limit < 1 || limit > 4096) throw new IllegalArgumentException("元数据目录分页上限不合法");
        String prefix = directory.isEmpty() ? "" : directory + "/";
        String child = dialect == Dialect.POSTGRESQL ? "split_part(substring(document_key from " + (prefix.length() + 1) + "),'/',1)"
                : "substring_index(substring(document_key," + (prefix.length() + 1) + "),'/',1)";
        return connection(db -> {
            String sql = "SELECT child FROM (SELECT DISTINCT " + child + " AS child FROM og_metadata_document WHERE document_key>=? AND document_key<?) names WHERE child>? ORDER BY child LIMIT ?";
            try (var stmt = statement(db, sql)) {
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

    <T> T connection(SqlRead<T> action) throws IOException {
        var tx = active.get();
        if (tx != null) try {
            return action.run(tx.connection);
        } catch (SQLException error) {
            tx.rollbackOnly = true;
            throw failure(error);
        }
        try (var db = source.getConnection()) {
            return action.run(db);
        } catch (SQLException error) {
            throw failure(error);
        }
    }

    @FunctionalInterface
    interface SqlRead<T> {
        T run(Connection db) throws SQLException, IOException;
    }

    PreparedStatement statement(Connection db, String sql) throws SQLException {
        var stmt = db.prepareStatement(sql);
        try {
            stmt.setQueryTimeout(remainingSeconds());
            return stmt;
        } catch (SQLException error) {
            stmt.close();
            throw error;
        }
    }

    Dialect dialect() {
        return dialect;
    }

    private int remainingSeconds() throws SQLTimeoutException {
        var tx = active.get();
        if (tx == null) return timeoutSeconds;
        long remaining = tx.deadline - System.nanoTime();
        if (remaining <= 0) throw new SQLTimeoutException("元数据事务预算已耗尽");
        return (int) Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(remaining + 999999999L));
    }

    private void configureTimeouts(Connection db) throws SQLException {
        try (var stmt = db.createStatement()) {
            stmt.setQueryTimeout(timeoutSeconds);
            if (dialect == Dialect.POSTGRESQL) {
                stmt.execute("SET LOCAL lock_timeout='" + timeoutSeconds * 1000 + "ms'");
                stmt.execute("SET LOCAL statement_timeout='" + timeoutSeconds * 1000 + "ms'");
            } else stmt.execute("SET SESSION innodb_lock_wait_timeout=" + timeoutSeconds);
        }
    }

    public static void validateKey(String key) {
        DocumentKey.requireDocument(key);
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM缺少SHA-256", error);
        }
    }

    private static MetadataFailure failure(SQLException error) {
        String state = error.getSQLState();
        boolean busy = error instanceof SQLTimeoutException || Set.of("55P03", "40P01", "40001", "57014", "HYT00", "HYT01", "S1T00").contains(Objects.toString(state, ""))
                || error.getErrorCode() == 1205 || error.getErrorCode() == 1213;
        var result = new MetadataFailure(busy ? MetadataFailure.Reason.STORE_BUSY : MetadataFailure.Reason.STORE_UNAVAILABLE,
                busy ? "元数据写入繁忙，请重读后处理冲突" : "元数据库暂不可用；写入结果可能未知，请按原标识核实，勿自动重放");
        result.initCause(error);
        return result;
    }
}
