package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.GraphServerTest;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 报告、资产并发变化、物理列漂移及幂等恢复使用现有Doris随机库验证。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class PublicationReviewDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();

    @Test
    void review_allHistoryForeignCardRiskAcknowledgementAndStaleSources_gateOnlyFirstCommit() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            setup.execute("CREATE VIEW people_mirror AS SELECT * FROM people");
            var http = new WorkbenchDorisTest();
            http.state = state;
            String root = "/workbench/api/graphs/example/", q = UUID.randomUUID().toString(), id = UUID.randomUUID().toString();
            try (var server = http.start(url)) {
                var schema = (ObjectNode) json.readTree(GraphFixtures.read(Path.of("examples/modern/schema.json")));
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", schema.toString(), true, 200);
                var query = new QueryAssets.Content("人员姓名", null, "MATCH (n:person) RETURN n.name", Map.of());
                for (int i = 0; i < 2; i++)
                    http.call(server, "PUT", root + "queries/" + q, json.writeValueAsString(Map.of("expectedRevision", i, "mappingVersion", 1, "content", query)), true, 200);
                var bound = new WorkbenchDocuments.Card("bound", "绑定卡片", "example", null, "{}", "table", 6, 320, q, 1L, null, null);
                http.call(server, "PUT", root + "dashboard", json.writeValueAsString(Map.of("expectedRevision", 0, "content", new WorkbenchDocuments.Dashboard("本图", List.of(bound)))), true, 200);
                var foreign = new WorkbenchDocuments.Card("foreign", "跨图独立卡片", "example", "MATCH (n:person) RETURN n.name", "{}", "table", 6, 320);
                http.call(server, "PUT", "/workbench/api/graphs/other/dashboard", json.writeValueAsString(Map.of("expectedRevision", 0, "content", new WorkbenchDocuments.Dashboard("外图", List.of(foreign)))), true, 200);
                ((ObjectNode) schema.at("/vertices/person")).put("table", "people_mirror");
                var draft = new WorkbenchDocuments.Draft(1L, json.treeToValue(schema, Schema.class), new WorkbenchDocuments.Editor(Map.of(), Map.of()));
                http.call(server, "PUT", root + "draft", json.writeValueAsString(Map.of("expectedRevision", 0, "content", draft)), true, 200);
                var intent = http.call(server, "POST", root + "publications/" + id + "/prepare", "{\"draftRevision\":1}", true, 200);
                String model = intent.get("modelRevision").asText(), path = root + "publications/" + id;
                String body = json.writeValueAsString(Map.of("modelRevision", model));
                http.call(server, "POST", path + "/review", body, false, 401);
                http.call(server, "POST", path, body, true, 409);
                var review = http.call(server, "POST", path + "/review", body, true, 200);
                assertTrue(review.at("/report/canCommit").asBoolean());
                assertTrue(review.at("/report/requiresAcknowledgement").asBoolean());
                assertEquals(2, review.at("/report/assets").size());
                assertEquals(2, review.at("/report/cards").size());
                assertTrue(review.at("/report/cards").toString().contains("other"));
                assertEquals("REVIEW_REQUIRED", review.at("/report/assets/0/candidateStatus").asText());
                assertEquals(review, http.call(server, "GET", path + "/reviews/" + review.get("digest").asText(), "", true, 200));
                var commit = (ObjectNode) json.readTree(body);
                commit.put("reviewDigest", review.get("digest").asText());
                http.call(server, "POST", path, commit.toString(), true, 409);
                commit.put("acknowledgeImpact", true);
                // 同图新查询修订使报告过期，不允许忽略新增影响后直接提交。
                http.call(server, "PUT", root + "queries/" + q, json.writeValueAsString(Map.of("expectedRevision", 2, "mappingVersion", 1, "content", query)), true, 200);
                http.call(server, "POST", path, commit.toString(), true, 409);
                assertEquals(1, http.call(server, "GET", "/graphs/example/schema", "", true, 200).get("version").asInt());
                review = http.call(server, "POST", path + "/review", body, true, 200);
                commit.put("reviewDigest", review.get("digest").asText());
                // 另一个图的相关卡片变更也必须使报告过期。
                http.call(server, "PUT", "/workbench/api/graphs/other/dashboard", json.writeValueAsString(Map.of("expectedRevision", 1, "content", new WorkbenchDocuments.Dashboard("外图改名", List.of(foreign)))), true, 200);
                http.call(server, "POST", path, commit.toString(), true, 409);
                review = http.call(server, "POST", path + "/review", body, true, 200);
                commit.put("reviewDigest", review.get("digest").asText());
                // 源视图类型在报告后变化，即便映射版本没变也要拒绝提交。
                setup.execute("CREATE OR REPLACE VIEW people_mirror AS SELECT person_id,full_name,CAST(age AS BIGINT) AS age FROM people");
                http.call(server, "POST", path, commit.toString(), true, 409);
                setup.execute("CREATE OR REPLACE VIEW people_mirror AS SELECT * FROM people");
                review = http.call(server, "POST", path + "/review", body, true, 200);
                commit.put("reviewDigest", review.get("digest").asText());
                assertEquals(2, http.call(server, "POST", path, commit.toString(), true, 200).get("version").asInt());
                // 原提交证据在资产变化后仍可回读，同标识无报告重试不重新提交或扫描。
                http.call(server, "PUT", root + "queries/" + q, json.writeValueAsString(Map.of("expectedRevision", 3, "mappingVersion", 2, "content", query)), true, 200);
                assertEquals(2, http.call(server, "POST", path, body, true, 200).get("version").asInt());
            }
        });
    }
}
