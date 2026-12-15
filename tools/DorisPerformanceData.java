import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;

/** 性能工具的数据准备与 JDBC 对照，只允许操作本轮随机测试库。 */
public class DorisPerformanceData {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        String action = args[0], database = args[1];
        if (!database.matches("graph_perf_[a-f0-9]{32}"))
            throw new IllegalArgumentException("只允许随机性能测试库");
        var properties = new Properties();
        properties.setProperty("user", System.getenv("GRAPH_USER"));
        properties.setProperty("password", System.getenv("GRAPH_PASSWORD"));
        properties.setProperty("connectTimeout", "3000");
        properties.setProperty("socketTimeout", "60000");
        try (var db = DriverManager.getConnection(System.getenv("DORIS_TEST_URL"), properties);
             var statement = db.createStatement()) {
            statement.setQueryTimeout(60);
            if (action.equals("drop")) {
                statement.execute("DROP DATABASE IF EXISTS " + database);
                System.out.println("{\"dropped\":true}");
                return;
            }
            if (action.equals("create")) {
                int nodes = Integer.parseInt(args[2]), fanout = Integer.parseInt(args[3]);
                if (nodes < 1000 || nodes > 1000000 || fanout < 1 || fanout > 10)
                    throw new IllegalArgumentException("数据规模超出工具边界");
                var versions = new LinkedHashMap<String, Object>();
                for (String kind : List.of("FRONTENDS", "BACKENDS")) {
                    var values = new ArrayList<String>();
                    try (var rows = statement.executeQuery("SHOW " + kind)) {
                        while (rows.next()) values.add(rows.getString("Version"));
                    }
                    versions.put(kind.toLowerCase(Locale.ROOT), values);
                }
                statement.execute("CREATE DATABASE " + database);
                statement.execute("USE " + database);
                statement.execute("CREATE TABLE people (id BIGINT NOT NULL, name VARCHAR(64)) "
                        + "UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 4 PROPERTIES (\"replication_num\"=\"1\")");
                for (String table : List.of("links", "chain")) {
                    // 按出边起点排序和分桶，使本轮出向邻接查询利用 Doris 的物理布局。
                    statement.execute("CREATE TABLE " + table + " (src BIGINT NOT NULL,id BIGINT NOT NULL,dst BIGINT NOT NULL) "
                            + "DUPLICATE KEY(src,id) DISTRIBUTED BY HASH(src) BUCKETS 4 "
                            + "PROPERTIES (\"replication_num\"=\"1\",\"bloom_filter_columns\"=\"dst\")");
                }
                statement.execute("INSERT INTO people SELECT number,CONCAT('person-',CAST(number AS STRING)) "
                        + "FROM numbers(\"number\"=\"" + nodes + "\")");
                statement.execute("INSERT INTO chain SELECT number,number,MOD(number+1," + nodes + ") "
                        + "FROM numbers(\"number\"=\"" + nodes + "\")");
                statement.execute("INSERT INTO links SELECT CAST(FLOOR(number/" + fanout + ") AS BIGINT),number,"
                        + "MOD(CAST(FLOOR(number/" + fanout + ") AS BIGINT)+MOD(number," + fanout + ")+1," + nodes + ") "
                        + "FROM numbers(\"number\"=\"" + (long) nodes * fanout + "\")");
                for (String table : List.of("people", "links", "chain")) {
                    try (var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                        rows.next();
                        versions.put(table + "Rows", rows.getLong(1));
                    }
                }
                System.out.println(JSON.writeValueAsString(versions));
                return;
            }
            if (!action.equals("baseline")) throw new IllegalArgumentException("未知操作");
            statement.execute("USE " + database);
            var baselines = new LinkedHashMap<String, Object>();
            for (String name : List.of("point", "one-hop", "two-hop-count", "five-hop")) {
                String sql = switch (name) {
                    case "point" -> "SELECT id,name FROM people WHERE id=?";
                    case "one-hop" -> "SELECT p.id FROM links e JOIN people p ON e.dst=p.id WHERE e.src=? ORDER BY p.id";
                    case "two-hop-count" -> "SELECT COUNT(*) FROM people a JOIN links e ON a.id=e.src "
                            + "JOIN people b ON e.dst=b.id JOIN links f ON b.id=f.src JOIN people c ON f.dst=c.id WHERE a.id=?";
                    case "five-hop" -> "SELECT p.id FROM chain a JOIN chain b ON a.dst=b.src "
                            + "JOIN chain c ON b.dst=c.src JOIN chain d ON c.dst=d.src JOIN chain e ON d.dst=e.src "
                            + "JOIN people p ON e.dst=p.id WHERE a.src=?";
                    default -> throw new IllegalArgumentException(name);
                };
                var samples = new ArrayList<Map<String, Object>>();
                try (var query = db.prepareStatement(sql)) {
                    query.setQueryTimeout(30);
                    for (int seed = 0; seed < 24; seed++) {
                        query.setLong(1, seed);
                        long started = System.nanoTime();
                        var result = new ArrayList<List<Object>>();
                        try (var rows = query.executeQuery()) {
                            while (rows.next()) {
                                var row = new ArrayList<Object>();
                                for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) row.add(rows.getObject(i));
                                result.add(row);
                            }
                        }
                        samples.add(Map.of("seed", seed, "elapsedMs", (System.nanoTime() - started) / 1000000.0, "rows", result));
                    }
                }
                baselines.put(name, samples);
            }
            System.out.println(JSON.writeValueAsString(baselines));
        }
    }
}
