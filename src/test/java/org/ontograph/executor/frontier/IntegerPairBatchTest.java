package org.ontograph.executor.frontier;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ReachabilitySql;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;

class IntegerPairBatchTest {
    @Test
    void append_signedBoundaryAndBatches_preserveExactKeysAndProbeLimit() throws Exception {
        var rows = new ArrayList<List<Object>>();
        String text = Long.MIN_VALUE + "," + Long.MAX_VALUE + ";0,-1;";
        var budget = new Query.ResultBudget();
        IntegerPairBatch.append(List.of(2L, text), rows, 3, budget);
        IntegerPairBatch.append(List.of(1L, "3,4;"), rows, 3, budget);
        assertEquals(List.of(List.of(Long.MIN_VALUE, Long.MAX_VALUE), List.of(0L, -1L), List.of(3L, 4L)), rows);
        assertThrows(SQLException.class, () -> IntegerPairBatch.append(List.of(1L, "3,4;"), rows, 3, budget));
    }

    @Test
    void append_badCountTruncatedAndInvalidKeys_rejectEntireRead() {
        for (String text : List.of("", "2,3", "1,;", ",1;", "2;5;", "x,1;", "1,2;3,4;", "9223372036854775808,2;"))
            assertThrows(SQLException.class, () -> IntegerPairBatch.append(List.of(1L, text),
                    new ArrayList<>(), 2, new Query.ResultBudget()), text);
        for (long count : List.of(0L, 2L, 257L))
            assertThrows(SQLException.class, () -> IntegerPairBatch.append(List.of(count, "1,2;"),
                    new ArrayList<>(), 300, new Query.ResultBudget()));
    }

    @Test
    void fits_smallBudgetsKeepNativeReadAndBindingsStayInsideLimit() {
        assertTrue(IntegerPairBatch.fits(100000, Query.ExecutionLimits.DEFAULT));
        assertFalse(IntegerPairBatch.fits(20, Query.ExecutionLimits.DEFAULT));
        assertFalse(IntegerPairBatch.fits(100000, new Query.ExecutionLimits(30, 1024, 8L << 20)));
        assertFalse(IntegerPairBatch.fits(100000, new Query.ExecutionLimits(30, 65536, 65536)));
        var plan = new Compiler.Plan("SELECT DISTINCT src AS source_id,dst AS target_id FROM e WHERE src=? LIMIT 513",
                List.of(10L));
        var physical = ReachabilitySql.integerBatches(plan);
        assertEquals(plan.parameters(), physical.parameters());
        assertTrue(physical.sql().contains("(" + plan.sql() + ") pairs"));
    }
}
