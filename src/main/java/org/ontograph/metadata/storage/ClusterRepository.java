package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.*;
import java.util.*;

import org.ontograph.cluster.ClusterFailure;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.SchemaPublication;

/**
 * 成员代次与执行归属，不保存查询、参数、结果、取消上下文或游标签名密钥。
 */
public final class ClusterRepository {
    public record Node(String name, String instance, String state, boolean live) {
    }

    public record Owner(String instance, String path, boolean live, boolean reserved) {
    }

    public record Lease(String subject, String graph, String id) {
    }

    private final MetadataDatabase database;

    public ClusterRepository(MetadataDatabase database) {
        this.database = Objects.requireNonNull(database);
    }

    public void verify() throws IOException {
        database.connection(db -> {
            try (var stmt = database.statement(db, "SELECT version FROM og_cluster_version WHERE singleton_id=1");
                 var rows = stmt.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != 1 || rows.next())
                    throw new IOException("集群存储结构版本不兼容，请执行对应V002脚本");
            }
            try (var stmt = database.statement(db,
                    "SELECT n.node_name,n.instance_id,n.state,n.lease_until,o.subject_hash,"
                            + "o.graph_name,o.execution_id,o.request_path,o.reserved,o.expires_at "
                            + "FROM og_cluster_node n LEFT JOIN og_execution_owner o ON "
                            + "n.instance_id=o.instance_id WHERE 1=0");
                 var ignored = stmt.executeQuery()) {
            }
            return null;
        });
    }

    private String future() {
        return database.dialect() == MetadataDatabase.Dialect.POSTGRESQL
                ? "CURRENT_TIMESTAMP+(? * INTERVAL '1 millisecond')"
                : "TIMESTAMPADD(MICROSECOND,?,CURRENT_TIMESTAMP(3))";
    }

    private void duration(PreparedStatement stmt, int index, long millis) throws SQLException {
        if (millis < 100 || millis > 86400000)
            throw new IllegalArgumentException("成员或归属保留期限超出范围");
        stmt.setLong(index, database.dialect() == MetadataDatabase.Dialect.POSTGRESQL ? millis : millis * 1000);
    }

    public void register(String name, String instance, long leaseMs) throws IOException {
        MappingStore.validateGraph(name);
        SchemaPublication.validateId(instance);
        database.clusterTransaction(db -> {
            String insert = database.dialect() == MetadataDatabase.Dialect.POSTGRESQL
                    ? "INSERT INTO og_cluster_node(node_name,instance_id,state,lease_until) "
                      + "VALUES (?,?,'STARTING',CURRENT_TIMESTAMP) ON CONFLICT(node_name) DO " + "NOTHING"
                    : "INSERT INTO og_cluster_node(node_name,instance_id,state,lease_until) "
                      + "VALUES (?,?,'STARTING',CURRENT_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE "
                      + "node_name=node_name";
            try (var stmt = database.statement(db, insert)) {
                stmt.setString(1, name);
                stmt.setString(2, instance);
                stmt.executeUpdate();
            }
            try (var stmt = database.statement(db, "SELECT instance_id,state,lease_until>CURRENT_TIMESTAMP(3) FROM "
                    + "og_cluster_node WHERE node_name=? FOR UPDATE")) {
                stmt.setString(1, name);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next())
                        throw new IOException("成员协调行缺失");
                    if (instance.equals(rows.getString(1)) && "STOPPED".equals(rows.getString(2)))
                        throw new ClusterFailure(503, "CLUSTER_INSTANCE_FENCED", "已退出的启动代次不能重新登记");
                    if (instance.equals(rows.getString(1)) && rows.getBoolean(3)
                            && !"STARTING".equals(rows.getString(2)))
                        return null;
                    if (!instance.equals(rows.getString(1)) && rows.getBoolean(3)
                            && !"STOPPED".equals(rows.getString(2)))
                        throw new ClusterFailure(503, "CLUSTER_NODE_IN_USE", "当前节点名称仍由另一启动代次持有，请排空原实例或等待故障探测完成");
                }
            }
            try (var stmt = database.statement(db, "UPDATE og_cluster_node SET instance_id=?,state='READY',lease_until="
                    + future() + " WHERE node_name=?")) {
                stmt.setString(1, instance);
                duration(stmt, 2, leaseMs);
                stmt.setString(3, name);
                stmt.executeUpdate();
            }
            return null;
        });
    }

    public void heartbeat(String name, String instance, String state, long leaseMs) throws IOException {
        if (!Set.of("READY", "DRAINING", "UNAVAILABLE", "STOPPED").contains(state))
            throw new IllegalArgumentException("无效的成员状态");
        database.clusterTransaction(db -> {
            try (var stmt = database.statement(db, "UPDATE og_cluster_node SET state=?,lease_until=" + future()
                    + " WHERE node_name=? AND instance_id=? AND state<>'STOPPED'")) {
                stmt.setString(1, state);
                duration(stmt, 2, leaseMs);
                stmt.setString(3, name);
                stmt.setString(4, instance);
                if (stmt.executeUpdate() != 1)
                    throw new ClusterFailure(503, "CLUSTER_INSTANCE_FENCED", "启动代次已失去成员归属，请停止接收新工作");
            }
            return null;
        });
    }

    public Node node(String instance) throws IOException {
        SchemaPublication.validateId(instance);
        return database.connection(db -> {
            try (var stmt = database.statement(db,
                    "SELECT node_name,instance_id,state,lease_until>CURRENT_TIMESTAMP(3) "
                            + "FROM og_cluster_node WHERE instance_id=?")) {
                stmt.setString(1, instance);
                try (var rows = stmt.executeQuery()) {
                    return rows.next()
                            ? new Node(rows.getString(1), rows.getString(2), rows.getString(3), rows.getBoolean(4))
                            : null;
                }
            }
        });
    }

    public List<Node> readyNodes() throws IOException {
        return database.connection(db -> {
            try (var stmt = database.statement(db,
                    "SELECT node_name,instance_id,state FROM og_cluster_node WHERE "
                            + "state='READY' AND lease_until>CURRENT_TIMESTAMP(3) ORDER BY node_name " + "LIMIT 256");
                 var rows = stmt.executeQuery()) {
                var result = new ArrayList<Node>();
                while (rows.next())
                    result.add(new Node(rows.getString(1), rows.getString(2), rows.getString(3), true));
                return List.copyOf(result);
            }
        });
    }

    public Owner find(String subject, String graph, String id) throws IOException {
        validate(subject, graph, id);
        return database.connection(db -> find(db, subject, graph, id));
    }

    private Owner find(Connection db, String subject, String graph, String id) throws SQLException {
        return find(db, subject, graph, id, false);
    }

    private Owner find(Connection db, String subject, String graph, String id, boolean locked) throws SQLException {
        try (var stmt = database.statement(db,
                "SELECT instance_id,request_path,expires_at>CURRENT_TIMESTAMP(3),"
                        + "reserved FROM og_execution_owner WHERE subject_hash=? AND "
                        + "graph_name=? AND execution_id=?" + (locked ? " FOR UPDATE" : ""))) {
            bindIdentity(stmt, subject, graph, id);
            try (var rows = stmt.executeQuery()) {
                return rows.next()
                        ? new Owner(rows.getString(1), rows.getString(2), rows.getBoolean(3), rows.getBoolean(4))
                        : null;
            }
        }
    }

    /**
     * 唯一键决定首次所有者；遇到并发候选时只读取获胜归属，不替换或重放执行。
     */
    public Owner claim(String subject, String graph, String id, String path, String instance, long recoveryMs)
            throws IOException {
        validate(subject, graph, id);
        SchemaPublication.validateId(instance);
        if (path == null || path.length() > 512 || !path.matches("/[A-Za-z0-9_/-]+"))
            throw new IllegalArgumentException("执行绑定路径不合法");
        return database.clusterTransaction(db -> {
            var existing = find(db, subject, graph, id);
            if (existing != null)
                return matching(existing, path);
            try (var stmt = database.statement(db, "SELECT state,lease_until>CURRENT_TIMESTAMP(3) FROM og_cluster_node "
                    + "WHERE instance_id=? FOR UPDATE")) {
                stmt.setString(1, instance);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next() || !rows.getBoolean(2) || !rows.getString(1).equals("READY"))
                        throw new ClusterFailure(503, "CLUSTER_NOT_ACCEPTING", "目标实例已退出或正在排空，请从首页重新展开或显式发起新执行");
                }
            }
            String insert = "INSERT INTO og_execution_owner(subject_hash,graph_name,execution_id,"
                    + "instance_id,request_path,expires_at) VALUES (?,?,?,?,?," + future() + ")";
            insert += database.dialect() == MetadataDatabase.Dialect.POSTGRESQL
                    ? " ON CONFLICT(subject_hash,graph_name,execution_id) DO NOTHING"
                    : " ON DUPLICATE KEY UPDATE execution_id=execution_id";
            try (var stmt = database.statement(db, insert)) {
                bindIdentity(stmt, subject, graph, id);
                stmt.setString(4, instance);
                stmt.setString(5, path);
                duration(stmt, 6, recoveryMs);
                stmt.executeUpdate();
            }
            var selected = find(db, subject, graph, id);
            if (selected == null)
                throw new IOException("执行归属写入后缺失");
            return matching(selected, path);
        });
    }

    private static Owner matching(Owner owner, String path) {
        if (!owner.path().equals(path))
            throw new ClusterFailure(409, "EXECUTION_CONFLICT", "执行标识已绑定其他路径，不能重复执行");
        if (!owner.live())
            throw ClusterFailure.unknown();
        return owner;
    }

    /**
     * 本地预留已建立后才确认；确认结果未知时，原实例可幂等回读，不允许新代次接管。
     */
    public void confirm(String subject, String graph, String id, String instance) throws IOException {
        validate(subject, graph, id);
        SchemaPublication.validateId(instance);
        database.clusterTransaction(db -> {
            var current = find(db, subject, graph, id, true);
            if (current == null || !current.live() || !current.instance().equals(instance))
                throw ClusterFailure.unknown();
            if (!current.reserved())
                try (var stmt = database.statement(db,
                        "UPDATE og_execution_owner SET reserved=TRUE WHERE subject_hash=? AND "
                                + "graph_name=? AND execution_id=? AND instance_id=?")) {
                    bindIdentity(stmt, subject, graph, id);
                    stmt.setString(4, instance);
                    if (stmt.executeUpdate() != 1)
                        throw ClusterFailure.unknown();
                }
            return null;
        });
    }

    public void refresh(String instance, Collection<Lease> leases, long recoveryMs) throws IOException {
        SchemaPublication.validateId(instance);
        var values = List.copyOf(leases);
        values.forEach(value -> validate(value.subject(), value.graph(), value.id()));
        if (values.size() > 65536)
            throw new IllegalArgumentException("执行归属批次过大");
        if (values.isEmpty())
            return;
        database.clusterTransaction(db -> {
            for (int offset = 0; offset < values.size(); offset += 128) {
                var batch = values.subList(offset, Math.min(offset + 128, values.size()));
                String marks = String.join(",", Collections.nCopies(batch.size(), "(?,?,?)"));
                try (var stmt = database.statement(db, "UPDATE og_execution_owner SET expires_at=" + future()
                        + " WHERE instance_id=? AND (subject_hash,graph_name,execution_id) IN (" + marks + ")")) {
                    duration(stmt, 1, recoveryMs);
                    stmt.setString(2, instance);
                    for (int i = 0; i < batch.size(); i++) {
                        var value = batch.get(i);
                        stmt.setString(3 + i * 3, hash(value.subject()));
                        stmt.setString(4 + i * 3, value.graph());
                        stmt.setString(5 + i * 3, value.id());
                    }
                    stmt.executeUpdate();
                }
            }
            return null;
        });
    }

    /**
     * 每轮最多清理1000条；活跃及终态可读期内的归属由原实例持续续期。
     */
    public int cleanup() throws IOException {
        return database.clusterTransaction(db -> {
            String sql = database.dialect() == MetadataDatabase.Dialect.POSTGRESQL
                    ? "DELETE FROM og_execution_owner WHERE ctid IN (SELECT ctid FROM "
                      + "og_execution_owner WHERE expires_at<CURRENT_TIMESTAMP ORDER BY "
                      + "expires_at LIMIT 1000)"
                    : "DELETE FROM og_execution_owner WHERE expires_at<CURRENT_TIMESTAMP(3) "
                      + "ORDER BY expires_at LIMIT 1000";
            try (var stmt = database.statement(db, sql)) {
                return stmt.executeUpdate();
            }
        });
    }

    private static void validate(String subject, String graph, String id) {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(id);
        if (subject == null || subject.isBlank() || subject.length() > 1024)
            throw new IllegalArgumentException("执行主体不合法");
    }

    private static String hash(String subject) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(subject.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void bindIdentity(PreparedStatement stmt, String subject, String graph, String id)
            throws SQLException {
        stmt.setString(1, hash(subject));
        stmt.setString(2, graph);
        stmt.setString(3, id);
    }
}
