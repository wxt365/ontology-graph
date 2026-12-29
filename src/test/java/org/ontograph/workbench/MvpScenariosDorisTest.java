package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.GraphServerTest;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 首版设计中明确列出的业务语义样例，不以大规模压测代替结果正确性。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class MvpScenariosDorisTest {
    @TempDir
    Path state;

    @Test
    void sameTypeAmountRebinding_requiresExplicitTrialAndPerCardConfirmation() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/workbench-mvp/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            var http = new WorkbenchDorisTest();
            http.state = state;
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            String root = "/workbench/api/graphs/sales/", query = java.util.UUID.randomUUID().toString(), card = root + "dashboards/default/cards/sales";
            try (var server = http.start(url)) {
                String schema = GraphFixtures.read(Path.of("examples/workbench-mvp/sales.json"));
                http.call(server, "PUT", "/graphs/sales/schema?expectedVersion=0", schema, true, 200);
                var content = new QueryAssets.Content("销售额", null, "MATCH (s:Sale) RETURN sum(s.amount)", Map.of());
                http.call(server, "PUT", root + "queries/" + query, json.writeValueAsString(Map.of("expectedRevision", 0, "mappingVersion", 1, "content", content)), true, 200);
                var board = new WorkbenchDocuments.Dashboard("销售概览", java.util.List.of(new WorkbenchDocuments.Card("sales", "含税销售额", "sales", null, "{}", "text", 6, 160, query, 1L, null, null)));
                http.call(server, "PUT", root + "dashboard", json.writeValueAsString(Map.of("expectedRevision", 0, "content", board)), true, 200);
                assertEquals(0, new java.math.BigDecimal("360.00").compareTo(http.call(server, "POST", card + "/execute", "{\"expectedRevision\":1}", true, 200).at("/rows/0/0").decimalValue()));
                http.call(server, "PUT", "/graphs/sales/schema?expectedVersion=1", schema.replace("gross_amount", "net_amount"), true, 200);
                var inspection = http.call(server, "POST", card + "/inspect", "{}", true, 200);
                assertEquals("REVIEW_REQUIRED", inspection.at("/query/status").asText());
                http.call(server, "POST", card + "/execute", "{\"expectedRevision\":1}", true, 409);
                String digest = inspection.at("/query/bindingDigest").asText();
                var trial = Map.of("revision", 1, "mappingVersion", 2, "acceptedBinding", digest);
                assertEquals(0, new java.math.BigDecimal("300.00").compareTo(http.call(server, "POST", root + "queries/" + query + "/execute", json.writeValueAsString(trial), true, 200).at("/rows/0/0").decimalValue()));
                var unchanged = http.call(server, "GET", root + "dashboard", "", true, 200);
                assertEquals(1, unchanged.get("revision").asInt());
                assertFalse(unchanged.at("/content/cards/0").hasNonNull("confirmedVersion"));
                var updated = (com.fasterxml.jackson.databind.node.ObjectNode) unchanged.get("content");
                ((com.fasterxml.jackson.databind.node.ObjectNode) updated.at("/cards/0")).put("title", "不含税销售额");
                http.call(server, "PUT", root + "dashboard", json.writeValueAsString(Map.of("expectedRevision", 1, "content", updated)), true, 200);
                http.call(server, "POST", card + "/confirm", json.writeValueAsString(Map.of("expectedRevision", 2, "mappingVersion", 2, "bindingDigest", digest)), true, 200);
                var actual = http.call(server, "POST", card + "/execute", "{\"expectedRevision\":3}", true, 200);
                assertEquals(2, actual.get("version").asInt());
                assertEquals(0, new java.math.BigDecimal("300.00").compareTo(actual.at("/rows/0/0").decimalValue()));
                assertEquals("不含税销售额", http.call(server, "GET", root + "dashboard", "", true, 200).at("/content/cards/0/title").asText());
            }
        });
    }

    @Test
    void optionalForeignKeyAndSharedIdentityOverview_matchNamedAcceptanceScenarios() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/workbench-mvp/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/orders/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/workbench-mvp/orders.json")), true, 200);
                var service = server.getBean(GraphService.class);
                var ordersGraph = service.schema("orders").orElseThrow();
                assertEquals(3, ((Number) service.query(ordersGraph, "MATCH (o:Order) RETURN count(DISTINCT o)", Map.of()).rows().getFirst().getFirst()).intValue());
                var orders = service.query(ordersGraph, "MATCH (o:Order)-[r:placedBy]->(c:Customer) RETURN o.id,c.id", Map.of()).rows();
                assertEquals(1, orders.size());
                assertEquals(2, ((Number) orders.getFirst().get(0)).intValue());
                assertEquals(42, ((Number) orders.getFirst().get(1)).intValue());
                assertEquals(0, ((Number) service.query(ordersGraph, "MATCH (o:Order {id:1})-[r:placedBy]->(c:Customer) RETURN count(r)", Map.of()).rows().getFirst().getFirst()).intValue());
                var quality = http.call(server, "POST", "/graphs/orders/quality/check", "{\"vertices\":[],\"edges\":[\"placedBy\"],\"checks\":[\"DANGLING_TARGET\"]}", true, 200);
                assertEquals(1, quality.at("/checks/0/violations").asInt(), quality.toString());
                http.call(server, "PUT", "/graphs/staff/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/workbench-mvp/people.json")), true, 200);
                var staffGraph = service.schema("staff").orElseThrow();
                for (var expected : Map.of("MATCH (n) RETURN count(DISTINCT n)", 100, "MATCH (n:Person) RETURN count(DISTINCT n)", 100,
                        "MATCH (n:Employee) RETURN count(DISTINCT n)", 20, "MATCH ()-[r]->() RETURN count(r)", 0).entrySet())
                    assertEquals(expected.getValue().intValue(), ((Number) service.query(staffGraph, expected.getKey(), Map.of()).rows().getFirst().getFirst()).intValue(), expected.getKey());
            }
        });
    }
}
