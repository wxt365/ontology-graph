package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.FixedPathSql;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

class FixedSqlPlannerTest {
    private Schema schema() {
        return new Schema(Map.of("N", GraphFixtures.mapping("nodes", "id", null, null, null, null,
                        Map.of("id", "id", "name", "name"))),
                Map.of("R", GraphFixtures.mapping("edges", "id", "N", "N", "src", "dst", Map.of())));
    }

    private String query(int hops, String property) {
        return "MATCH (:N {" + property + ":$value})" + "-[:R]->(:N)".repeat(hops - 1)
                + "-[:R]->(n:N) RETURN n.id";
    }

    @Test
    void compile_identityAnchoredChain_usesOneSqlWithOriginalTimeoutAndBindings() {
        var result = Compiler.compile(schema(), query(5, "id"), Map.of("value", 42L), 100);
        var sql = assertInstanceOf(FixedPathSql.class, result.execution());
        assertEquals(5000, sql.timeoutMs());
        assertEquals(java.util.List.of(42L), sql.plan().parameters());
        assertFalse(sql.plan().sql().contains("__frontier"));
        assertTrue(sql.plan().sql().contains("JOIN"));
    }

    @Test
    void compile_nonIdentityOrLongerChain_keepsFrontierAndHopLimits() {
        assertInstanceOf(VariablePath.class, Compiler.compile(schema(), query(5, "name"), Map.of("value", "a"), 100).execution());
        assertInstanceOf(VariablePath.class, Compiler.compile(schema(), query(9, "id"), Map.of("value", 42L), 100).execution());
        var limits = new TraversalLimits(4, 1000, 5000, 20000, 1000, 128, 5000);
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), query(5, "id"), Map.of("value", 42L), 100, limits));
    }
}
