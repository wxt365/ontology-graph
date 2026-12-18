import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.neo4j.driver.exceptions.SessionExpiredException;

/** 首批PULL后保留未消费结果，等外部终止原节点；旧结果必须失败，新连接才能重新查询。 */
public final class Phase2DockerBoltFailureProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[0].matches("route-[a-f0-9-]+"))
            throw new IllegalArgumentException("仅允许本轮演练图和握手文件");
        var config = Config.builder().withMaxConnectionPoolSize(1).withFetchSize(1)
                .withConnectionTimeout(3, TimeUnit.SECONDS)
                .withConnectionAcquisitionTimeout(5, TimeUnit.SECONDS)
                .withMaxTransactionRetryTime(0, TimeUnit.SECONDS).build();
        var auth = AuthTokens.basic(System.getenv("GRAPH_PHASE2_HTTP_USER"),
                System.getenv("GRAPH_PHASE2_HTTP_PASSWORD"));
        String uri = System.getenv("GRAPH_PHASE2_BOLT_URI");
        String failure;
        try (var driver = GraphDatabase.driver(uri, auth, config);
             var session = driver.session(SessionConfig.forDatabase(args[0]))) {
            var result = session.run("MATCH (p:person) RETURN p.name AS name ORDER BY name");
            if (!result.next().get("name").asString().equals("josh"))
                throw new AssertionError("首条记录与独立预期不一致");
            Files.writeString(Path.of(args[1]), "READY", StandardOpenOption.CREATE_NEW);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!Files.exists(Path.of(args[2]))) {
                if (System.nanoTime() >= deadline) throw new AssertionError("未观察到外部故障握手");
                Thread.sleep(50);
            }
            try {
                result.list();
                throw new AssertionError("旧Bolt连接的未消费结果不应在原节点退出后完整返回");
            } catch (ServiceUnavailableException | SessionExpiredException expected) {
                failure = expected.getClass().getSimpleName();
            }
        }
        // 与旧Result的继续消费区分：使用显式新驱动、新连接和新的一次RUN。
        try (var fresh = GraphDatabase.driver(uri, auth, config);
             var session = fresh.session(SessionConfig.forDatabase(args[0]))) {
            if (session.run("MATCH (p:person) RETURN count(*) AS total").single().get("total").asLong() != 4)
                throw new AssertionError("健康节点的新查询结果错误");
        }
        System.out.println("PASSED " + failure);
    }
}
