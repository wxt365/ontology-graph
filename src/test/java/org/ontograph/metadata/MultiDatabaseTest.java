package org.ontograph.metadata;

import java.util.List;
import java.util.Map;
import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;

import static com.zaxxer.hikari.SQLExceptionOverride.Override.CONTINUE_EVICT;
import static com.zaxxer.hikari.SQLExceptionOverride.Override.DO_NOT_EVICT;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;

class MultiDatabaseTest {
    private static final ObjectMapper JSON = Schema.strictMapper(new ObjectMapper());
    private static final String LEGACY = """
            {"vertices":{"Origin":{"table":"entity","id":"id","properties":{"name":"name"}}},"edges":{}}
            """;
    private static final String THREE = """
            {"vertices":{
              "Origin":{"catalog":"internal","database":"db_a","table":"entity","id":"id","properties":{"name":"name"}},
              "Target":{"catalog":"internal","database":"db_b","table":"entity","id":"id","properties":{"name":"name"}}},
             "edges":{"LINKS":{"catalog":"internal","database":"db_c","table":"links","id":"edge_id",
              "src":"origin_id","dst":"target_id","from":"Origin","to":"Target","properties":{}}}}
            """;

    @Test void mapping_requiresEveryLocationAndPreservesIt() throws Exception {
        var legacy = JSON.readValue(LEGACY, Schema.class);
        assertThrows(IllegalArgumentException.class, () -> Schema.validate(legacy));
        assertThrows(IllegalArgumentException.class, () -> legacy.vertices().get("Origin").source());
        assertThrows(IllegalArgumentException.class, () -> Schema.validate(JSON.readValue(
                THREE.replace("\"catalog\":\"internal\",\"database\":\"db_c\",", ""), Schema.class)));
        assertFalse(JSON.writeValueAsString(legacy).contains("catalog"));
        assertFalse(JSON.writeValueAsString(legacy).contains("database"));
        var schema = Schema.validate(JSON.readValue(THREE, Schema.class));
        assertEquals(schema, JSON.readValue(JSON.writeValueAsString(schema), Schema.class));
        var origin = schema.vertices().get("Origin");
        assertEquals(origin.source(), origin.withProperties(Map.of()).source());
        assertNotEquals(origin.source().key(), schema.vertices().get("Target").source().key());
        var sql = Compiler.compile(schema, "MATCH (a:Origin)-[r:LINKS]->(b:Target) RETURN a.name, b.name").sql();
        assertTrue(sql.contains("`internal`.`db_a`.`entity`"), sql);
        assertTrue(sql.contains("`internal`.`db_b`.`entity`"), sql);
        assertTrue(sql.contains("`internal`.`db_c`.`links`"), sql);
        assertFalse(sql.contains("FROM `entity`"));
    }

    @Test void mapping_missingHalfOrExplicitNull_rejectedBeforeExecution() {
        for (var extra : List.of("\"catalog\":\"internal\",", "\"database\":\"db_b\",",
                "\"database\":\"\",\"catalog\":\"internal\",", "\"catalog\":\"internal\",\"database\":\"db.b\",")) {
            assertThrows(IllegalArgumentException.class, () -> Schema.validate(JSON.readValue(
                    LEGACY.replace("\"table\":", extra + "\"table\":"), Schema.class)));
        }
        for (var extra : List.of("\"catalog\":null,", "\"database\":null,", "\"database\":123,")) {
            assertThrows(IOException.class, () -> JSON.readValue(
                    LEGACY.replace("\"table\":", extra + "\"table\":"), Schema.class));
        }
        for (var name : List.of("db.table", "db`", "foo bar", "select *", "jdbc:mysql://host"))
            assertThrows(IllegalArgumentException.class, () -> new SourceRef("internal", "db", name));
    }

    @Test void oldMappingAndPartiallyBoundDraftAreRejected() throws Exception {
        var old = JSON.readValue(LEGACY, Schema.class);
        var codec = new MappingDocumentCodec(JSON);
        var bytes = JSON.writeValueAsBytes(new MappingStore.Published(1, old));
        var error = assertThrows(SourceFailure.class, () -> codec.decode(bytes));
        assertEquals(409, error.status());
        assertEquals("INCOMPLETE_SOURCE_LOCATION", error.code());
        assertDoesNotThrow(() -> SourceRef.validateDraft(null, null, "", "vertex"));
        assertThrows(IllegalArgumentException.class, () -> SourceRef.validateDraft(null, null, "entity", "vertex"));
        assertThrows(IllegalArgumentException.class, () -> SourceRef.validateDraft("internal", null, "", "vertex"));
    }

    @Test void policy_explicitScope_defaultClosedAndPrefixesLiteral() throws Exception {
        var schema = JSON.readValue(THREE, Schema.class);
        var single = SourcePolicy.SINGLE.bind("db_a");
        single.check("internal", "db_a");
        assertEquals(403, assertThrows(SourceFailure.class, () -> single.check(schema)).status());
        var configured = new SourcePolicy(true, List.of(
                new SourcePolicy.Scope("internal", List.of("db_a"), List.of("biz_"), null, null)));
        configured.check("internal", "biz_sales");
        assertThrows(SourceFailure.class, () -> configured.check("internal", "bizXsales"));
        assertThrows(SourceFailure.class, () -> configured.check("internal", "information_schema"));
        assertThrows(SourceFailure.class, () -> configured.check("other", "db_a"));
        assertThrows(IllegalArgumentException.class, () -> new SourcePolicy(true, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                new SourcePolicy.Scope("internal", List.of(), List.of(""), null, null));
        assertEquals(403, assertThrows(SourceFailure.class, () -> configured.check(schema)).status());
    }

    @Test void pool_onlyKnownDorisStatementFailuresKeepTheConnection() {
        var errors = new DorisConnectionErrors();
        for (var message : List.of("Permission denied", "Unknown column", "Unknown table")) {
            var statement = new SQLException(message, "HY000", 1105);
            assertEquals(DO_NOT_EVICT, errors.adjudicate(statement));
            assertEquals(CONTINUE_EVICT, errors.adjudicate(new SQLException(message, "08S01", 1105)));
            assertEquals(CONTINUE_EVICT, errors.adjudicate(new SQLTimeoutException(message, "HY000", 1105)));
            statement.setNextException(new SQLException("lost", "08S01"));
            assertEquals(CONTINUE_EVICT, errors.adjudicate(statement));
        }
        assertEquals(CONTINUE_EVICT, errors.adjudicate(new SQLException("other", "HY000", 1105)));
    }

    @Test void endpoint_integerDisplayWidth_isNotStorageWidth() {
        assertEquals("bigint", DorisSchemaValidator.comparableType("BIGINT(20)"));
        assertNotEquals("bigint", DorisSchemaValidator.comparableType("int(11)"));
        assertNotEquals("varchar(20)", DorisSchemaValidator.comparableType("VARCHAR(32)"));
        assertNotEquals("decimal(12,2)", DorisSchemaValidator.comparableType("decimal(12,3)"));
    }
}
