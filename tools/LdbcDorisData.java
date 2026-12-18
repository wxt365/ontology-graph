import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.sql.*;
import java.time.ZoneOffset;
import java.util.*;

/** LDBC 只读验收的建表、计数和 JDBC 对照，仅允许本轮随机库。 */
public class LdbcDorisData {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        String action = args[0], database = args[1];
        boolean ownedExisting = Set.of("install-owned", "check", "analyze", "query").contains(action) && args.length >= 3
                && database.matches("graph_ui_[a-f0-9]{32}")
                && Files.readString(Path.of(args[args.length - 1])).equals(database);
        boolean installOwned = ownedExisting && action.equals("install-owned");
        if (!database.matches("graph_perf_[a-f0-9]{32}") && !ownedExisting)
            throw new IllegalArgumentException("只允许随机验收库");
        var properties = new Properties();
        properties.setProperty("user", System.getenv("GRAPH_USER"));
        properties.setProperty("password", System.getenv("GRAPH_PASSWORD"));
        properties.setProperty("connectTimeout", "3000");
        properties.setProperty("socketTimeout", "60000");
        try (var db = DriverManager.getConnection(System.getenv("DORIS_TEST_URL"), properties);
             var statement = db.createStatement()) {
            statement.setQueryTimeout(30);
            if (action.equals("drop")) {
                statement.execute("DROP DATABASE IF EXISTS " + database);
                System.out.println("{\"dropped\":true}");
                return;
            }
            if (action.equals("create") || installOwned) {
                // Docker验收只在已有所有权标记的随机库安装表，不接管或删除其他库。
                if (!installOwned) statement.execute("CREATE DATABASE " + database);
                statement.execute("USE " + database);
                String tail = " BUCKETS 4 PROPERTIES ('replication_num'='1')";
                statement.execute("CREATE TABLE snb_person (id BIGINT NOT NULL,first_name VARCHAR(128),last_name VARCHAR(128),"
                        + "gender VARCHAR(20),birthday DATE,created DATETIME(3),ip VARCHAR(64),browser VARCHAR(64),city BIGINT)"
                        + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + tail);
                statement.execute("CREATE TABLE snb_city (id BIGINT NOT NULL) DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + tail);
                statement.execute("CREATE TABLE snb_post (id BIGINT NOT NULL,creator BIGINT)"
                        + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + tail);
                statement.execute("CREATE TABLE snb_comment (id BIGINT NOT NULL,creator BIGINT,parent BIGINT,created DATETIME(3),content STRING)"
                        + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + tail);
                statement.execute("CREATE TABLE snb_knows (src BIGINT NOT NULL,id VARCHAR(256) NOT NULL,dst BIGINT NOT NULL,created DATETIME(3))"
                        + " DUPLICATE KEY(src,id) DISTRIBUTED BY HASH(src)" + tail);
                statement.execute("CREATE VIEW snb_message AS SELECT id,creator FROM snb_post UNION ALL SELECT id,creator FROM snb_comment");
                System.out.println("{\"created\":true}");
                return;
            }
            statement.execute("USE " + database);
            if (action.equals("analyze")) {
                var tables = List.of("snb_person", "snb_city", "snb_post", "snb_comment", "snb_knows");
                // 只收集本轮随机库的表统计信息，不修改Doris全局配置或其他库。
                for (String table : tables) statement.execute("ANALYZE TABLE " + table + " WITH SYNC");
                System.out.println(JSON.writeValueAsString(Map.of("tables", tables, "mode", "WITH SYNC")));
                return;
            }
            if (action.equals("check")) {
                var values = new LinkedHashMap<String, Object>();
                for (String table : List.of("snb_person", "snb_city", "snb_post", "snb_comment", "snb_knows", "snb_message")) {
                    try (var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                        rows.next();
                        values.put(table, rows.getLong(1));
                    }
                }
                for (String kind : List.of("FRONTENDS", "BACKENDS")) {
                    var versions = new ArrayList<String>();
                    try (var rows = statement.executeQuery("SHOW " + kind)) {
                        while (rows.next()) versions.add(rows.getString("Version"));
                    }
                    values.put(kind.toLowerCase(Locale.ROOT), versions);
                }
                System.out.println(JSON.writeValueAsString(values));
                return;
            }
            if (!action.equals("query")) throw new IllegalArgumentException("未知操作");
            var results = new LinkedHashMap<String, Object>();
            for (var entry : JSON.readTree(Files.readString(Path.of(args[2]))).get("cases")) {
                if (entry.get("sql").isNull()) continue;
                String sql = entry.get("sql").asText();
                if (!sql.startsWith("SELECT ")) throw new IllegalArgumentException("仅接受对照只读查询");
                try (var query = db.prepareStatement(sql)) {
                    query.setQueryTimeout(30);
                    for (int i = 0; i < entry.get("bindings").size(); i++)
                        query.setLong(i + 1, entry.get("bindings").get(i).longValue());
                    long started = System.nanoTime();
                    var values = new ArrayList<List<Object>>();
                    var columns = new ArrayList<String>();
                    try (var rows = query.executeQuery()) {
                        var metadata = rows.getMetaData();
                        for (int i = 1; i <= metadata.getColumnCount(); i++) columns.add(metadata.getColumnLabel(i));
                        while (rows.next()) {
                            var row = new ArrayList<Object>();
                            for (int i = 1; i <= columns.size(); i++) {
                                Object value = rows.getObject(i);
                                if (value instanceof java.sql.Timestamp timestamp)
                                    value = timestamp.toLocalDateTime().toInstant(ZoneOffset.UTC).toString();
                                else if (value instanceof java.time.LocalDateTime time)
                                    value = time.toInstant(ZoneOffset.UTC).toString();
                                else if (value instanceof java.sql.Date || value instanceof java.time.LocalDate)
                                    value = value.toString();
                                row.add(value);
                            }
                            values.add(row);
                        }
                    }
                    results.put(entry.get("id").asText(), Map.of("columns", columns, "rows", values,
                            "elapsedMs", (System.nanoTime() - started) / 1000000.0));
                }
            }
            System.out.println(JSON.writeValueAsString(results));
        }
    }
}
