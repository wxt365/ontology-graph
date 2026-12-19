package org.ontograph.analysis;

import java.sql.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.planner.Compiler;
import org.springframework.util.unit.DataSize;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisJdbcTest {
    @Test
    void scan_singleRowBudgetDoesNotMistakeCumulativeTransportForRetainedProjection() throws Exception {
        var db = mock(Connection.class); var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class); var metadata = mock(ResultSetMetaData.class);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows); when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        var counter = new AtomicInteger(); when(rows.next()).thenAnswer(call -> counter.incrementAndGet() <= 10);
        when(rows.getObject(1)).thenReturn("x".repeat(100));
        var base = AnalysisProperties.DEFAULT;
        var limits = new AnalysisProperties("", 1, 0, 1, 100, 100, DataSize.ofBytes(256), base.maxResultBytes(),
                base.maxDiskBytes(), DataSize.ofBytes(256), 10000, 5, 60000, 1000, 100);
        var run = new AnalysisRun(limits, new QueryCancellation(), ignored -> {});
        var read = new AtomicInteger();
        AnalysisJdbc.scan(db, new Compiler.Plan("SELECT value FROM source", List.of(), new ResultShape(List.of(new ResultShape.Scalar()))),
                run, row -> read.incrementAndGet());
        assertEquals(10, read.get()); assertEquals(10, run.snapshot().jdbcRows());
        verify(statement, times(1)).close(); verify(rows, times(1)).close();
    }
}
