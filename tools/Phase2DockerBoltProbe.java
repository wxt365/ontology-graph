import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;

/** 使用显式指定的Neo4j测试驱动经统一入口查询；单次RUN，不透明重试。 */
public final class Phase2DockerBoltProbe {
    public static void main(String[] args) {
        boolean check = args.length == 1 && args[0].equals("--check");
        if (args.length != 1 || !check && !args[0].matches("route-[a-f0-9-]+"))
            throw new IllegalArgumentException("仅允许本轮演练图");
        var config = Config.builder().withMaxConnectionPoolSize(1)
                .withConnectionTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .withConnectionAcquisitionTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .withMaxTransactionRetryTime(0, java.util.concurrent.TimeUnit.SECONDS).build();
        if (check) {
            // 直接Bolt驱动在首次RUN前不建业务连接；提前验证客户端运行依赖能否装配。
            try (var driver = GraphDatabase.driver("bolt://127.0.0.1:1", AuthTokens.none(), config)) {
                System.out.println("READY");
            }
            return;
        }
        var auth = AuthTokens.basic(System.getenv("GRAPH_PHASE2_HTTP_USER"),
                System.getenv("GRAPH_PHASE2_HTTP_PASSWORD"));
        try (var driver = GraphDatabase.driver(System.getenv("GRAPH_PHASE2_BOLT_URI"), auth, config);
             var session = driver.session(SessionConfig.forDatabase(args[0]))) {
            var result = session.run("MATCH (p:person) RETURN count(*) AS total");
            if (result.single().get("total").asLong() != 4)
                throw new AssertionError("Bolt查询结果不符合独立预期");
            result.consume();
            System.out.println("PASSED");
        }
    }
}
