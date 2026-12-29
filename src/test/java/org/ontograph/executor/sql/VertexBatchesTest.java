package org.ontograph.executor.sql;

import org.ontograph.GraphFixtures;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.ResultSetMetaData;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VertexBatchesTest {
    private final Schema schema = new Schema(
            Map.of("P", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of("name", "name"))),
            Map.of("R", GraphFixtures.mapping("links", "id", "P", "P", "src", "dst", Map.of())));

    private boolean eligible(String cypher) {
        return Compiler.compile(schema, cypher, Map.of(), Compiler.MAX_ROWS).batchableVertices();
    }

    @Test
    void compile_onlyUnorderedFullInventoryAndVertexCountsAreCandidates() {
        assertTrue(eligible("MATCH (p:P) RETURN DISTINCT p"));
        assertTrue(eligible("MATCH (p)-[r:R]->(q) RETURN p,count(DISTINCT r),count(DISTINCT q)"));
        assertFalse(eligible("MATCH (p:P) RETURN p"));
        assertFalse(eligible("MATCH (p:P) RETURN DISTINCT p LIMIT 5000"));
        assertFalse(eligible("MATCH (p:P) RETURN DISTINCT p SKIP 1"));
        assertFalse(eligible("MATCH (p:P {name:'a'}) RETURN DISTINCT p"));
        assertFalse(eligible("MATCH (p:P) RETURN DISTINCT p.name"));
        assertFalse(eligible("MATCH (p)-[r:R]->(q) RETURN DISTINCT r"));
        assertFalse(eligible("MATCH (p)-[r:R]->(q) RETURN p,count(r) AS n ORDER BY n"));
    }

    @Test
    void transfer_shapeAndBatchCountMismatch_failClosed() throws Exception {
        var transfer = new VertexBatches.Transfer(3, true);
        var metadata = mock(ResultSetMetaData.class);
        when(metadata.getColumnCount()).thenReturn(3);
        assertThrows(SQLException.class, () -> transfer.inspect(metadata));
        var result = mock(ResultSet.class);
        when(result.getInt(1)).thenReturn(0, 17, 16);
        assertThrows(SQLException.class, () -> transfer.count(result));
        assertThrows(SQLException.class, () -> transfer.count(result));
        assertEquals(16, transfer.count(result));
    }
}
