package org.ontograph.metadata.storage;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.ontograph.workbench.QueryHistoryMaintenance;
import org.ontograph.workbench.ReachabilityAssets;
import org.ontograph.workbench.LocalAnalysisAssets;
import org.ontograph.workbench.WeightedPathAssets;

/**
 * 共享库的持久读取要求。只在显式维护命令中提升，启动验证不自动修改版本或能力。
 */
public final class MetadataReaderFloor {
    // 运行时声明、FILE/共享库门槛和快照导入共用同一份只读清单。新增项追加，保持接口原有顺序。
    private static final List<String> SUPPORTED = List.of(
            QueryHistoryMaintenance.CAPABILITY, ReachabilityAssets.CAPABILITY,
            LocalAnalysisAssets.CAPABILITY, WeightedPathAssets.CAPABILITY,
            org.ontograph.metadata.SourceRef.CAPABILITY);

    /** 当前程序能读取的格式，与某个部署已启用的要求分别管理。 */
    public static List<String> supportedCapabilities() {
        return SUPPORTED;
    }

    private MetadataReaderFloor() {
    }

    public record Status(int metadataVersion, List<String> requiredCapabilities) {
        public Status {
            requiredCapabilities = List.copyOf(requiredCapabilities);
        }
    }

    public record Enabled(Status floor, boolean reused) {
    }

    static void validateCapability(String capability) {
        if (capability == null || !SUPPORTED.contains(capability)) {
            throw new IllegalArgumentException("读取门槛包含不支持的能力");
        }
    }

    static Status read(MetadataDatabase database, Connection connection, boolean lockVersion) throws SQLException {
        int version;
        try (var statement = database.statement(connection,
                "SELECT version FROM og_metadata_version WHERE singleton_id=1" + (lockVersion ? " FOR UPDATE" : ""));
             var rows = statement.executeQuery()) {
            if (!rows.next()) throw new IllegalStateException("元数据版本标记缺失");
            version = rows.getInt(1);
            if (rows.next() || version != 2 && version != 3) {
                throw new IllegalStateException("元数据结构版本不兼容，需要核对部署脚本及程序读取能力");
            }
        }
        if (version == 2) return new Status(2, List.of());
        var required = capabilities(database, connection);
        if (required.isEmpty()) throw new IllegalStateException("版本3的持久读取要求缺失，拒绝启动");
        return new Status(3, required);
    }

    private static List<String> capabilities(MetadataDatabase database, Connection connection) throws SQLException {
        var required = new ArrayList<String>();
        try (var statement = database.statement(connection,
                "SELECT capability FROM og_metadata_reader_floor ORDER BY capability LIMIT 129");
             var rows = statement.executeQuery()) {
            while (rows.next()) {
                String capability = rows.getString(1);
                if (capability == null || !SUPPORTED.contains(capability)
                        || required.contains(capability) || required.size() >= 128) {
                    throw new IllegalStateException("元数据库要求本程序不支持的读取能力，拒绝启动");
                }
                required.add(capability);
            }
        }
        return List.copyOf(required);
    }

    /**
     * 调用方先独占冻结闸门；能力记录和版本提升在同一个事务提交，版本不能单独提前发布。
     */
    static Enabled enable(MetadataDatabase database, Connection connection, String capability) throws SQLException {
        var current = read(database, connection, true);
        if (current.metadataVersion() == 3 && current.requiredCapabilities().contains(capability)) {
            return new Enabled(current, true);
        }
        // 版本2下可能有DDL已部署但尚未启用的表；未知预置要求同样不能被覆盖或忽略。
        capabilities(database, connection);
        String insert = "INSERT INTO og_metadata_reader_floor(capability) VALUES (?)"
                + (database.dialect() == MetadataDatabase.Dialect.POSTGRESQL ? " ON CONFLICT DO NOTHING"
                : " ON DUPLICATE KEY UPDATE capability=capability");
        try (var statement = database.statement(connection, insert)) {
            statement.setString(1, capability);
            statement.executeUpdate();
        }
        if (current.metadataVersion() == 2) {
            try (var statement = database.statement(connection,
                    "UPDATE og_metadata_version SET version=3 WHERE singleton_id=1 AND version=2")) {
                if (statement.executeUpdate() != 1) throw new IllegalStateException("读取门槛启用时版本标记已变化");
            }
        }
        return new Enabled(read(database, connection, false), false);
    }
}
