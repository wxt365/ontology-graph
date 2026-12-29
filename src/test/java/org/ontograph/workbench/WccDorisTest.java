package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.GraphServerTest;
import org.ontograph.analysis.AnalysisJobs;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

/** 现有Doris随机库验证WCC异步生命周期及完整分页；不操作FE/BE生命周期。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class WccDorisTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final WorkbenchDorisTest http = new WorkbenchDorisTest();

    private ServletWebServerApplicationContext start(String url, String... extra) {
        http.state = root.resolve("schemas");
        var arguments = new ArrayList<>(List.of(
                "--server.port=0", "--management.server.port=0", "--graph.bolt.port=0", "--graph.bolt.enabled=true",
                "--graph.http.username=workbench", "--graph.http.password=test-password",
                "--graph.bolt.username=workbench", "--graph.bolt.password=test-password",
                "--graph.state-dir=" + http.state, "--graph.jdbc-url=" + url,
                "--spring.main.banner-mode=off", "--logging.level.root=WARN"));
        arguments.addAll(List.of(extra));
        return (ServletWebServerApplicationContext) SpringApplication.run(org.ontograph.GraphServer.class, arguments.toArray(String[]::new));
    }

    private String job(String id) { return "/workbench/api/graphs/wcc/analysis/local/" + id; }
    private String id(String label, Object key) { return ElementLookup.scope("wcc") + GraphValue.elementId(false, label, key); }

    private JsonNode done(ServletWebServerApplicationContext server, String path) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (true) {
            var status = http.call(server, "GET", path, "", true, 200);
            if (Set.of("SUCCEEDED", "FAILED", "CANCELLED", "INTERRUPTED", "EXPIRED").contains(status.path("state").asText())) return status;
            if (System.nanoTime() >= deadline) fail("WCC作业未按期结束 " + status);
            Thread.sleep(25);
        }
    }

    @Test
    void wcc_restBoltPinnedInputRestartAndCompletePages_matchIndependentComponents() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String tail = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE nodes (id BIGINT NOT NULL) DUPLICATE KEY(id)" + tail);
            setup.execute("CREATE TABLE software (id BIGINT NOT NULL) DUPLICATE KEY(id)" + tail);
            setup.execute("CREATE TABLE links (id BIGINT NOT NULL,src BIGINT,dst BIGINT) DUPLICATE KEY(id)" + tail);
            setup.execute("CREATE TABLE uses (id BIGINT NOT NULL,src BIGINT,dst BIGINT) DUPLICATE KEY(id)" + tail);
            setup.execute("INSERT INTO nodes VALUES (1),(1),(2),(3),(4),(5),(6)");
            setup.execute("INSERT INTO software VALUES (1),(2)");
            setup.execute("INSERT INTO links VALUES (1,1,2),(2,3,2),(2,3,2),(3,3,3),(4,4,5),(5,4,5),(6,6,999)");
            setup.execute("INSERT INTO uses VALUES (1,1,1),(2,999,2)");
            var schema = new Schema(Map.of("P", GraphFixtures.mapping("nodes", "id", null, null, null, null, Map.of()),
                    "S", GraphFixtures.mapping("software", "id", null, null, null, null, Map.of())),
                    Map.of("R", GraphFixtures.mapping("links", "id", "P", "P", "src", "dst", Map.of()),
                            "U", GraphFixtures.mapping("uses", "id", "P", "S", "src", "dst", Map.of())));
            var projection = Map.of("mappingVersion", 1, "vertexLabels", List.of("P", "S"), "relationshipTypes", List.of("R", "U"));
            String jobId = UUID.randomUUID().toString();
            var expected = Set.of(Set.of(id("P", 1), id("P", 2), id("P", 3), id("S", 1)),
                    Set.of(id("P", 4), id("P", 5)), Set.of(id("P", 6)), Set.of(id("S", 2)));
            JsonNode terminal;
            try (var server = start(url)) {
                http.call(server, "PUT", "/graphs/wcc/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                http.call(server, "PUT", job(jobId), json.writeValueAsString(projection), false, 401);
                for (String invalid : List.of("null", "{}", json.writeValueAsString(projection).replace("\"mappingVersion\":1", "\"mappingVersion\":1.5"),
                        json.writeValueAsString(projection).replace("}", ",\"unknown\":true}")))
                    http.call(server, "PUT", job(UUID.randomUUID().toString()), invalid, true, 400);
                http.call(server, "PUT", job(jobId), json.writeValueAsString(projection), true, 202);
                terminal = done(server, job(jobId));
                assertEquals("SUCCEEDED", terminal.path("state").asText(), terminal.toString());
                assertEquals(8, terminal.path("resultRows").asLong());
                assertEquals(4, terminal.path("components").asLong());
                assertEquals(8, terminal.at("/progress/vertices").asLong());
                assertEquals(6, terminal.at("/progress/edges").asLong());
                assertTrue(terminal.at("/progress/sqlExecutions").asLong() > 0);
                assertEquals("MATERIALIZED_OBSERVATION", terminal.path("consistency").asText());
                assertEquals(terminal.path("inputDigest"), http.call(server, "PUT", job(jobId), json.writeValueAsString(projection), true, 202).path("inputDigest"));
                var changed = new HashMap<String, Object>(projection); changed.put("relationshipTypes", List.of("R"));
                http.call(server, "PUT", job(jobId), json.writeValueAsString(changed), true, 409);
                var members = new HashMap<String, Set<String>>();
                String cursor = null;
                int rows = 0;
                do {
                    var page = http.call(server, "GET", job(jobId) + "/results?limit=3" + (cursor == null ? "" : "&after=" + cursor), "", true, 200);
                    assertEquals(terminal.path("inputDigest"), page.path("inputDigest"));
                    for (var row : page.path("rows")) {
                        members.computeIfAbsent(row.get(1).asText(), ignored -> new HashSet<>()).add(row.get(0).asText()); rows++;
                    }
                    cursor = page.path("nextAfter").isNull() ? null : page.path("nextAfter").asText();
                } while (cursor != null);
                assertEquals(8, rows); assertEquals(expected, new HashSet<>(members.values()));
                assertFalse(terminal.toString().contains("workbench"));
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(org.ontograph.bolt.BoltServer.class).port(),
                        AuthTokens.basic("workbench", "test-password")); var session = driver.session(SessionConfig.forDatabase("wcc"))) {
                    var options = Map.of("ownerNode", "local", "jobId", jobId);
                    var status = session.run("CALL algo.wccStatus($options)", Map.of("options", options));
                    assertEquals("SUCCEEDED", status.single().get("job").get("state").asString()); status.consume();
                    var page = session.run("CALL algo.wccResults($options)", Map.of("options", Map.of("ownerNode", "local", "jobId", jobId, "limit", 3)));
                    assertEquals(3, page.single().get("page").get("rows").size()); page.consume();
                    String second = UUID.randomUUID().toString();
                    var submitted = session.run("CALL algo.wccSubmit($options)", Map.of("options", Map.of("ownerNode", "local", "jobId", second, "projection", projection)));
                    assertEquals(second, submitted.single().get("job").get("id").asString()); submitted.consume();
                    assertEquals("SUCCEEDED", done(server, job(second)).path("state").asText());
                }
                setup.execute("INSERT INTO links VALUES (1,4,6)");
                String conflicting = UUID.randomUUID().toString();
                http.call(server, "PUT", job(conflicting), json.writeValueAsString(projection), true, 202);
                var conflict = done(server, job(conflicting));
                assertEquals("FAILED", conflict.path("state").asText());
                assertEquals("ANALYSIS_EDGE_CONFLICT", conflict.at("/failure/code").asText());
                assertEquals(8, http.call(server, "GET", job(jobId) + "/results", "", true, 200).path("rows").size(),
                        "源数据变化不应重算或覆盖已成功结果");
                // 在线查询与健康池不承担作业连接，作业完成后本池借出归零。
                assertEquals(0, server.getBean(com.zaxxer.hikari.HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
            try (var server = start(url)) {
                var restored = http.call(server, "GET", job(jobId), "", true, 200);
                assertEquals(terminal.path("inputDigest"), restored.path("inputDigest"));
                assertEquals(terminal.path("ownerInstance"), restored.path("ownerInstance"));
                assertEquals(8, http.call(server, "GET", job(jobId) + "/results?limit=100", "", true, 200).path("rows").size());
                http.call(server, "GET", "/workbench/api/graphs/other/analysis/local/" + jobId, "", true, 404);
                http.call(server, "DELETE", job(jobId), "", true, 200);
                http.call(server, "GET", job(jobId), "", true, 404);
            }
        });
    }

    @Test
    void wcc_compositeLargeIntAliasesEmptyGraphLimitsAndRecovery() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String tail = " DISTRIBUTED BY HASH(site,id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE entities (site VARCHAR(32) NOT NULL,id LARGEINT NOT NULL) DUPLICATE KEY(site,id)" + tail);
            setup.execute("CREATE TABLE members (site VARCHAR(32) NOT NULL,id LARGEINT NOT NULL) DUPLICATE KEY(site,id)" + tail);
            setup.execute("CREATE TABLE dependencies (id BIGINT NOT NULL,ss VARCHAR(32),si LARGEINT,ts VARCHAR(32),ti LARGEINT)"
                    + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')");
            String large = "170141183460469231731687303715884105727";
            setup.execute("INSERT INTO entities VALUES ('图:;'," + large + "),('图:;',2),('图:;',3)");
            setup.execute("INSERT INTO members VALUES ('图:;',2),('图:;',2)");
            setup.execute("INSERT INTO dependencies VALUES (1,'图:;'," + large + ",'图:;',3),(2,'图:;',2,'图:;',3),(3,'图:;',2,'图:;',3)");
            var primary = GraphFixtures.mapping("entities", null, null, null, null, null, Map.of(), List.of("site", "id"), null, null);
            var child = GraphFixtures.mapping("members", null, null, null, null, null, Map.of(), List.of("site", "id"), null, null);
            var edge = GraphFixtures.mapping("dependencies", "id", "C", "P", null, null, Map.of(), null, List.of("ss", "si"), List.of("ts", "ti"));
            var schema = new Schema(Map.of("P", primary, "C", child), Map.of("R", edge), Map.of("C", "P"));
            var projection = Map.of("mappingVersion", 1, "vertexLabels", List.of("P", "C"), "relationshipTypes", List.of("R"));
            try (var server = start(url, "--graph.analysis.max-vertices=2")) {
                http.call(server, "PUT", "/graphs/wcc/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                String id = UUID.randomUUID().toString();
                http.call(server, "PUT", job(id), json.writeValueAsString(projection), true, 202);
                var failed = done(server, job(id));
                assertEquals("FAILED", failed.path("state").asText());
                assertEquals("VERTICES", failed.at("/failure/constraint").asText());
                http.call(server, "GET", job(id) + "/results", "", true, 409);
            }
            try (var server = start(url, "--graph.analysis.max-edges=1")) {
                String id = UUID.randomUUID().toString();
                http.call(server, "PUT", job(id), json.writeValueAsString(projection), true, 202);
                var failed = done(server, job(id));
                assertEquals("FAILED", failed.path("state").asText());
                assertEquals("EDGES", failed.at("/failure/constraint").asText());
                http.call(server, "GET", job(id) + "/results", "", true, 409);
            }
            try (var server = start(url)) {
                String id = UUID.randomUUID().toString();
                http.call(server, "PUT", job(id), json.writeValueAsString(projection), true, 202);
                var result = done(server, job(id));
                assertEquals("SUCCEEDED", result.path("state").asText(), result.toString());
                assertEquals(3, result.path("resultRows").asLong()); assertEquals(2, result.path("components").asLong());
                assertEquals(2, result.at("/progress/edges").asLong(), "仅子标签成员的边进入投影，重复成员不放大");
                var rows = http.call(server, "GET", job(id) + "/results", "", true, 200).path("rows");
                String isolated = id("P", new org.ontograph.model.GraphKey.Tuple(List.of("图:;", large)));
                boolean found = false;
                for (var row : rows) if (row.get(0).asText().equals(isolated)) {assertEquals(1, row.get(2).asLong()); found = true;}
                assertTrue(found, "复合LARGEINT身份必须无损保留");
                String noEdges = UUID.randomUUID().toString();
                http.call(server, "PUT", job(noEdges), json.writeValueAsString(Map.of("mappingVersion", 1,
                        "vertexLabels", List.of("P", "C"), "relationshipTypes", List.of())), true, 202);
                var independent = done(server, job(noEdges));
                assertEquals("SUCCEEDED", independent.path("state").asText());
                assertEquals(3, independent.path("components").asLong());
                assertEquals(0, independent.at("/progress/edges").asLong());
                var onlyVertices = new Schema(Map.of("P", primary), Map.of());
                http.call(server, "PUT", "/graphs/isolates/schema?expectedVersion=0", json.writeValueAsString(onlyVertices), true, 200);
                String isolatedJob = "/workbench/api/graphs/isolates/analysis/local/" + UUID.randomUUID();
                http.call(server, "PUT", isolatedJob, json.writeValueAsString(Map.of("mappingVersion", 1,
                        "vertexLabels", List.of("P"), "relationshipTypes", List.of())), true, 202);
                var isolatedResult = done(server, isolatedJob);
                assertEquals("SUCCEEDED", isolatedResult.path("state").asText());
                assertEquals(3, isolatedResult.path("components").asLong());
                setup.execute("TRUNCATE TABLE entities"); setup.execute("TRUNCATE TABLE members");
                String empty = UUID.randomUUID().toString();
                http.call(server, "PUT", job(empty), json.writeValueAsString(projection), true, 202);
                var noRows = done(server, job(empty));
                assertEquals("SUCCEEDED", noRows.path("state").asText(), noRows.toString());
                assertEquals(0, noRows.path("resultRows").asLong()); assertEquals(0, noRows.path("components").asLong());
                assertTrue(http.call(server, "GET", job(empty) + "/results", "", true, 200).path("rows").isEmpty());
            }
        });
    }


    @Test
    void wcc_inflightDorisCancellationTimeoutAndLaterLegalRequestReleaseResources() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String tail = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE people (id BIGINT NOT NULL) DUPLICATE KEY(id)" + tail);
            setup.execute("CREATE TABLE links (id BIGINT NOT NULL,src BIGINT,dst BIGINT) DUPLICATE KEY(id)" + tail);
            setup.execute("INSERT INTO people VALUES (1),(2)");
            setup.execute("CREATE VIEW slow_people AS SELECT CAST(SLEEP(5)+1 AS BIGINT) AS id");
            var slow = new Schema(Map.of("P", GraphFixtures.mapping("slow_people", "id", null, null, null, null, Map.of())),
                    Map.of("R", GraphFixtures.mapping("links", "id", "P", "P", "src", "dst", Map.of())));
            var fast = new Schema(Map.of("P", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of())), slow.edges());
            var projection = Map.of("mappingVersion", 1, "vertexLabels", List.of("P"), "relationshipTypes", List.of("R"));
            try (var server = start(url)) {
                http.call(server, "PUT", "/graphs/wcc/schema?expectedVersion=0", json.writeValueAsString(slow), true, 200);
                String cancelled = UUID.randomUUID().toString();
                http.call(server, "PUT", job(cancelled), json.writeValueAsString(projection), true, 202);
                long until = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                boolean inFlight = false;
                while (!inFlight && System.nanoTime() < until) {
                    try (var processes = setup.executeQuery("SHOW FULL PROCESSLIST")) {
                        while (processes.next()) {
                            String sql = processes.getString("Info");
                            if (sql != null && sql.startsWith("SELECT DISTINCT") && sql.contains("slow_people")) inFlight = true;
                        }
                    }
                    if (!inFlight) Thread.sleep(10);
                }
                assertTrue(inFlight, "须先在Doris观察到本次投影SQL，不能把提交前取消冒充在途取消");
                http.call(server, "POST", job(cancelled) + "/cancel", "{}", true, 200);
                assertEquals("CANCELLED", done(server, job(cancelled)).path("state").asText());
                assertEquals(0, ((com.zaxxer.hikari.HikariDataSource) server.getBean(org.ontograph.analysis.AnalysisConnections.class).source())
                        .getHikariPoolMXBean().getActiveConnections());
                http.call(server, "PUT", "/graphs/wcc/schema?expectedVersion=1", json.writeValueAsString(fast), true, 200);
                String recovered = UUID.randomUUID().toString();
                http.call(server, "PUT", job(recovered), json.writeValueAsString(Map.of("mappingVersion", 2,
                        "vertexLabels", List.of("P"), "relationshipTypes", List.of("R"))), true, 202);
                assertEquals("SUCCEEDED", done(server, job(recovered)).path("state").asText());
            }
            try (var server = start(url, "--graph.analysis.timeout-ms=100")) {
                http.call(server, "PUT", "/graphs/wcc/schema?expectedVersion=2", json.writeValueAsString(slow), true, 200);
                String timed = UUID.randomUUID().toString();
                http.call(server, "PUT", job(timed), json.writeValueAsString(Map.of("mappingVersion", 3,
                        "vertexLabels", List.of("P"), "relationshipTypes", List.of("R"))), true, 202);
                var result = done(server, job(timed));
                assertEquals("FAILED", result.path("state").asText());
                assertEquals("ANALYSIS_TIMEOUT", result.at("/failure/code").asText());
                assertEquals(0, ((com.zaxxer.hikari.HikariDataSource) server.getBean(org.ontograph.analysis.AnalysisConnections.class).source())
                        .getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void wcc_mediumStaticProjectionIncludesAllMembersAndRecordsLoadingComputingWritingSeparately() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String tail = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE medium_people (id BIGINT NOT NULL) DUPLICATE KEY(id)" + tail);
            setup.execute("CREATE TABLE medium_links (id BIGINT NOT NULL,src BIGINT,dst BIGINT) DUPLICATE KEY(id)" + tail);
            setup.execute("INSERT INTO medium_people SELECT number+1 FROM numbers('number'='20001')");
            setup.execute("INSERT INTO medium_links SELECT number+1,number+1,number+2 FROM numbers('number'='9999')");
            setup.execute("INSERT INTO medium_links SELECT number+10000,10001,number+10002 FROM numbers('number'='9999')");
            setup.execute("INSERT INTO medium_links VALUES (19999,1,2),(20000,20001,20001)");
            var schema = new Schema(Map.of("P", GraphFixtures.mapping("medium_people", "id", null, null, null, null, Map.of())),
                    Map.of("R", GraphFixtures.mapping("medium_links", "id", "P", "P", "src", "dst", Map.of())));
            try (var server = start(url)) {
                http.call(server, "PUT", "/graphs/wcc/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                String id = UUID.randomUUID().toString();
                http.call(server, "PUT", job(id), json.writeValueAsString(Map.of("mappingVersion", 1,
                        "vertexLabels", List.of("P"), "relationshipTypes", List.of("R"))), true, 202);
                var status = done(server, job(id));
                assertEquals("SUCCEEDED", status.path("state").asText(), status.toString());
                assertEquals(20001, status.path("resultRows").asLong()); assertEquals(3, status.path("components").asLong());
                assertEquals(20000, status.at("/progress/edges").asLong());
                for (String phase : List.of("load", "compute", "write")) assertTrue(status.at("/progress/stageMs").has(phase));
                int count = 0; String after = null; var sizes = new TreeMap<Long, Integer>();
                do {
                    var page = http.call(server, "GET", job(id) + "/results?limit=1000" + (after == null ? "" : "&after=" + after), "", true, 200);
                    for (var row : page.path("rows")) {sizes.merge(row.get(2).asLong(), 1, Integer::sum); count++;}
                    after = page.path("nextAfter").isNull() ? null : page.path("nextAfter").asText();
                } while (after != null);
                assertEquals(20001, count); assertEquals(Map.of(10000L, 20000, 1L, 1), sizes);
                Path observation = Path.of("target", "wcc-medium-" + id + ".json");
                java.nio.file.Files.writeString(observation, json.writeValueAsString(Map.of("job", status,
                        "dorisScannedRows", "UNKNOWN_NOT_PROFILED", "capacityAccepted", false)));
            }
        });
    }

}
