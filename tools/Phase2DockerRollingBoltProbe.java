import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.TransientException;

/** 持有真实旧包的未消费结果，排空期间继续PULL，但同一连接上的新RUN必须拒绝。 */
public final class Phase2DockerRollingBoltProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[0].matches("route-[a-f0-9-]+"))
            throw new IllegalArgumentException("仅允许本轮演练图及握手文件");
        var config = Config.builder().withFetchSize(1).withMaxConnectionPoolSize(1)
                .withConnectionTimeout(3, TimeUnit.SECONDS)
                .withConnectionAcquisitionTimeout(5, TimeUnit.SECONDS)
                .withMaxTransactionRetryTime(0, TimeUnit.SECONDS).build();
        var auth = AuthTokens.basic(System.getenv("GRAPH_PHASE2_HTTP_USER"),
                System.getenv("GRAPH_PHASE2_HTTP_PASSWORD"));
        try (var driver = GraphDatabase.driver(System.getenv("GRAPH_PHASE2_BOLT_URI"), auth, config);
             var session = driver.session(SessionConfig.forDatabase(args[0]))) {
            var result = session.run("MATCH (p:person) RETURN p.name AS name ORDER BY name");
            if (!result.next().get("name").asString().equals("josh"))
                throw new AssertionError("首条记录错误");
            Files.writeString(Path.of(args[1]), "READY", StandardOpenOption.CREATE_NEW);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!Files.exists(Path.of(args[2]))) {
                if (System.nanoTime() >= deadline) throw new AssertionError("未观察到排空握手");
                Thread.sleep(50);
            }
            var remaining = result.list(row -> row.get("name").asString());
            if (!remaining.equals(List.of("marko", "peter", "vadas")))
                throw new AssertionError("排空截断了已经接受的旧结果");
            try {
                session.run("MATCH (p:person) RETURN count(*) AS total").consume();
                throw new AssertionError("排空旧连接仍接受新RUN");
            } catch (TransientException expected) {
                // 这是新RUN的明确拒绝，不是已受理结果的失败或自动重放。
            }
        }
        System.out.println("PASSED");
    }
}
