import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** 只向已经确认归属的阶段三临时库添加精确权重视图与 SF1 的 person/knows 子集。 */
public class Phase3AnalysisData {
    public static void main(String[] args) throws Exception {
        String database = args[1];
        if (!args[0].equals("analysis") || !database.matches("graph_perf_[a-f0-9]{32}")
                || !Files.readString(Path.of(args[2])).equals(database))
            throw new IllegalArgumentException("没有临时库所有权");
        try (var db = DriverManager.getConnection(System.getenv("DORIS_TEST_URL"),
                System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
             var sql = db.createStatement()) {
            sql.execute("USE " + database);
            sql.execute("CREATE VIEW cost_points AS SELECT person_id FROM analytics_people WHERE person_id<4096");
            sql.execute("CREATE VIEW cost_edges AS SELECT source_id,edge_id,target_id,"
                    + "CAST(0.25 AS DECIMAL(10,2)) AS cost FROM analytics_knows WHERE source_id<4096 AND target_id<4096");
            String layout = " DISTRIBUTED BY HASH(id) BUCKETS 4 PROPERTIES ('replication_num'='1')";
            sql.execute("CREATE TABLE snb_people (id BIGINT NOT NULL) UNIQUE KEY(id)" + layout);
            sql.execute("CREATE TABLE snb_knows (id BIGINT NOT NULL,src BIGINT NOT NULL,dst BIGINT NOT NULL)"
                    + " DUPLICATE KEY(id)" + layout);
            Path data = Path.of(args[3]);
            load(sql, "snb_people", data.resolve("person_0_0.csv"), false);
            load(sql, "snb_knows", data.resolve("person_knows_person_0_0.csv"), true);
            System.out.println("{}");
        }
    }

    private static void load(Statement sql, String table, Path csv, boolean edge) throws Exception {
        try (var reader = Files.newBufferedReader(csv)) {
            reader.readLine();
            int count = 0;
            var batch = new ArrayList<String>();
            for (String line; (line = reader.readLine()) != null;) {
                String[] fields = line.split("\\|", 3);
                long id = Long.parseLong(fields[0]);
                count++;
                batch.add(edge ? "(" + count + "," + id + "," + Long.parseLong(fields[1]) + ")" : "(" + id + ")");
                if (batch.size() == 5000) {
                    sql.execute("INSERT INTO " + table + " VALUES " + String.join(",", batch));
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) sql.execute("INSERT INTO " + table + " VALUES " + String.join(",", batch));
            try (var result = sql.executeQuery("SELECT COUNT(*) FROM " + table)) {
                if (!result.next() || result.getLong(1) != count) throw new SQLException("SF1 行数不匹配");
            }
        }
    }
}
