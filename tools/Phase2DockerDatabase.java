import java.nio.file.*;
import java.sql.*;

/** Docker演练只管理本次随机库，CREATE确认后先落所有权标记，安装中途失败仍可独立清理。 */
public final class Phase2DockerDatabase {
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[1].matches("graph_ui_[a-f0-9]{32}"))
            throw new IllegalArgumentException("随机测试库参数不合法");
        Path marker = Path.of(args[2]);
        try (var db = DriverManager.getConnection(System.getenv("DORIS_TEST_URL"), System.getenv("GRAPH_USER"),
                System.getenv("GRAPH_PASSWORD")); var statement = db.createStatement()) {
            if (args[0].equals("drop")) {
                if (!Files.exists(marker) || !Files.readString(marker).equals(args[1]))
                    throw new IllegalArgumentException("未取得该测试库所有权，拒绝删除");
                statement.execute("DROP DATABASE IF EXISTS " + args[1]);
                return;
            }
            if (!args[0].equals("create") || Files.exists(marker))
                throw new IllegalArgumentException("创建动作或所有权标记不合法");
            statement.execute("CREATE DATABASE " + args[1]);
            Files.writeString(marker, args[1], StandardOpenOption.CREATE_NEW);
            statement.execute("USE " + args[1]);
            for (String file : new String[]{"examples/modern/doris.sql", "examples/workbench-exploration/doris.sql"})
                for (String sql : Files.readString(Path.of(file)).split(";"))
                    if (!sql.isBlank()) statement.execute(sql);
            statement.execute("CREATE VIEW cancel_slow AS SELECT number AS id,SLEEP(15) AS delayed FROM numbers(\"number\"=\"1\")");
        }
    }
}
