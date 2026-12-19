import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** 3A确定性规模图；仅操作带本轮所有权标记的随机库，不管理Doris进程。 */
public final class Phase3DorisData {
    public static void main(String[] args) throws Exception {
        if (args.length < 3 || !args[1].matches("graph_perf_[a-f0-9]{32}"))
            throw new IllegalArgumentException("随机测试库参数不合法");
        String action = args[0], database = args[1];
        Path marker = Path.of(args[2]);
        var properties = new Properties();
        properties.setProperty("user", System.getenv("GRAPH_USER"));
        properties.setProperty("password", System.getenv("GRAPH_PASSWORD"));
        properties.setProperty("connectTimeout", "3000");
        properties.setProperty("socketTimeout", "60000");
        try (var db = DriverManager.getConnection(System.getenv("DORIS_TEST_URL"), properties);
             var statement = db.createStatement()) {
            statement.setQueryTimeout(60);
            if (action.equals("drop")) {
                if (!Files.exists(marker) || !Files.readString(marker).equals(database))
                    throw new IllegalArgumentException("没有随机库所有权，拒绝删除");
                statement.execute("DROP DATABASE IF EXISTS " + database);
                System.out.println("{\"dropped\":true}");
                return;
            }
            if (!action.equals("create") || args.length != 5 || Files.exists(marker))
                throw new IllegalArgumentException("创建动作或所有权标记不合法");
            int nodes = Integer.parseInt(args[3]), fanout = Integer.parseInt(args[4]);
            if (nodes < 129 || nodes > 50000 || fanout < 1 || fanout > 16)
                throw new IllegalArgumentException("数据规模超出工具边界");
            // 请求发出后若连接中断，不能靠缺少成功标记推断数据库一定没有创建。
            Files.writeString(Path.of(marker + ".intent"), database, StandardOpenOption.CREATE_NEW);
            statement.execute("CREATE DATABASE " + database);
            Files.writeString(marker, database, StandardOpenOption.CREATE_NEW);
            statement.execute("USE " + database);
            String layout = " BUCKETS 4 PROPERTIES ('replication_num'='1')";
            for (String kind : List.of("people", "artifacts")) {
                String id = kind.equals("people") ? "person_id" : "artifact_id";
                String label = kind.equals("people") ? "person" : "artifact";
                statement.execute("CREATE TABLE analytics_" + kind + " (" + id
                        + " BIGINT NOT NULL,name VARCHAR(64)) UNIQUE KEY(" + id + ") DISTRIBUTED BY HASH(" + id + ")" + layout);
                statement.execute("INSERT INTO analytics_" + kind + " SELECT number,CONCAT('" + label
                        + "-',CAST(number AS STRING)) FROM numbers('number'='" + nodes + "')");
            }
            for (String kind : List.of("knows", "uses"))
                statement.execute("CREATE TABLE analytics_" + kind
                        + " (source_id BIGINT NOT NULL,edge_id BIGINT NOT NULL,target_id BIGINT NOT NULL)"
                        + " DUPLICATE KEY(source_id,edge_id) DISTRIBUTED BY HASH(source_id)" + layout);
            int active = nodes - 1, edges = active * fanout;
            String source = "CAST(FLOOR(number/" + fanout + ") AS BIGINT)";
            statement.execute("INSERT INTO analytics_knows SELECT " + source + ",number,MOD("
                    + source + "+MOD(number," + fanout + ")+1," + active + ") FROM numbers('number'='" + edges + "')");
            statement.execute("INSERT INTO analytics_knows VALUES (0," + edges + ",0),(0," + (edges + 1) + ",1),"
                    + "(0," + (edges + 1) + ",1)");
            statement.execute("INSERT INTO analytics_uses SELECT 0,number,number FROM numbers('number'='" + active + "')");
            statement.execute("INSERT INTO analytics_uses VALUES (0," + active + ",0)");
            var report = new LinkedHashMap<String, Object>();
            for (String table : List.of("people", "artifacts", "knows", "uses")) {
                try (var rows = statement.executeQuery("SELECT COUNT(*) FROM analytics_" + table)) {
                    rows.next();
                    report.put(table, rows.getLong(1));
                }
                statement.execute("ANALYZE TABLE analytics_" + table + " WITH SYNC");
            }
            report.put("statistics", "WITH SYNC");
            var versions = new ArrayList<String>();
            try (var rows = statement.executeQuery("SHOW BACKENDS")) {
                while (rows.next()) versions.add(rows.getString("Version"));
            }
            report.put("backendVersions", versions);
            System.out.println(new ObjectMapper().writeValueAsString(report));
        }
    }
}
