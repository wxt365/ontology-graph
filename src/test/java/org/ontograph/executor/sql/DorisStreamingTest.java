package org.ontograph.executor.sql;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.GraphServer;
import org.ontograph.GraphServerTest;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

/** 使用实际Connector/J和Spring装配，验证流式查询不再覆盖Doris会话的网络期限。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class DorisStreamingTest {
    @TempDir Path state;

    @Test
    void query_streamingFrontier_preservesSessionWriteTimeoutAndReleasesConnection() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String layout = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE nodes (id BIGINT NOT NULL) UNIQUE KEY(id)" + layout);
            setup.execute("CREATE TABLE edges (id BIGINT NOT NULL,src BIGINT,dst BIGINT) UNIQUE KEY(id)" + layout);
            setup.execute("INSERT INTO nodes VALUES (0),(1)");
            setup.execute("INSERT INTO edges VALUES (10,0,1),(20,1,0),(30,0,1)");
            try (var server = (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class,
                    "--server.port=0", "--management.server.port=0", "--graph.bolt.enabled=false",
                    "--graph.http.username=", "--graph.http.password=", "--graph.state-dir=" + state,
                    "--graph.jdbc-url=" + url, "--spring.datasource.hikari.maximum-pool-size=1",
                    "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
                var service = server.getBean(GraphService.class);
                var schema = new Schema(Map.of("N", GraphFixtures.mapping("nodes", "id", null, null, null, null,
                        Map.of("id", "id"))), Map.of("R", GraphFixtures.mapping("edges", "id", "N", "N", "src", "dst", Map.of())));
                var published = service.publish("streaming", schema);
                var pool = server.getBean(HikariDataSource.class);
                assertEquals("0", pool.getDataSourceProperties().get("netTimeoutForStreamingResults").toString());
                assertEquals("60000", pool.getDataSourceProperties().get("socketTimeout").toString());
                try (var connection = pool.getConnection(); var statement = connection.createStatement()) {
                    // 120只是本轮测试会话的识别值，不修改全局Doris参数。
                    statement.execute("SET net_write_timeout=120");
                }
                var result = service.query(published,
                        "MATCH (a:N {id:0})-[:R*0..4]->(b:N) RETURN count(*)", Map.of());
                assertEquals(List.of(List.of(7L)), result.rows());
                try (var connection = pool.getConnection(); var statement = connection.createStatement();
                     var rows = statement.executeQuery("SELECT @@session.net_write_timeout")) {
                    assertTrue(rows.next());
                    assertEquals(120, rows.getLong(1));
                }
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            }
        });
    }
}
