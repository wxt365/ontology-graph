import java.nio.file.*;
import java.sql.*;

/** 只在随机独立库安装示例；测试脚本必须在finally中删除同一个库。 */
public class WorkbenchUiDatabase {
    public static void main(String[] args) throws Exception {
        String name = args[1];
        if (!name.matches("graph_ui_[a-f0-9]{32}")) throw new IllegalArgumentException("非法测试库名");
        try (var db = DriverManager.getConnection(System.getenv("DORIS_TEST_URL"), System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
             var statement = db.createStatement()) {
            if (args[0].equals("drop")) { statement.execute("DROP DATABASE IF EXISTS " + name); return; }
            if (!args[0].equals("create")) throw new IllegalArgumentException("非法操作");
            statement.execute("CREATE DATABASE " + name); statement.execute("USE " + name);
            for (String file : new String[]{"examples/modern/doris.sql", "examples/workbench-exploration/doris.sql", "examples/workbench-mvp/doris.sql"})
                for (String sql : Files.readString(Path.of(file)).split(";")) if (!sql.isBlank()) statement.execute(sql);
            statement.execute("CREATE VIEW weighted_knows AS SELECT edge_id,source_id,target_id,"
                    + "CAST(weight AS DECIMAL(10,2)) AS cost FROM knows");
            statement.execute("CREATE VIEW people_mirror AS SELECT * FROM people");
            statement.execute("CREATE VIEW cancel_slow AS SELECT number AS id,SLEEP(15) AS delayed FROM numbers(\"number\"=\"1\")");
        }
    }
}
