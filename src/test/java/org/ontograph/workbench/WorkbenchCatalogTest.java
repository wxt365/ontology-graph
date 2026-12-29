package org.ontograph.workbench;

import java.nio.file.Path;
import java.sql.*;
import java.util.concurrent.*;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.SourceDirectory;
import org.ontograph.metadata.SourcePolicy;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkbenchCatalogTest {
    @TempDir
    Path state;

    @Test
    void tables_literalPrefixAndExplicitDatabase_areBoundAndBounded() throws Exception {
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        var meta = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(meta);
        when(meta.getUserName()).thenReturn("reader");
        var directory = new SourceDirectory(SourcePolicy.SINGLE.bind("graph_demo"), connection);
        assertTrue(directory.tables("internal", "graph_demo", "orders_%=", 10, null).items().isEmpty());
        verify(connection).prepareStatement(contains("TABLE_SCHEMA = ?"));
        verify(statement).setString(1, "internal");
        verify(statement).setString(2, "graph_demo");
        verify(statement).setString(4, "orders=_=%==%");
        verify(statement).setQueryTimeout(intThat(seconds -> seconds > 0 && seconds <= 10));
        verify(statement).close();
        verify(rows).close();
    }

    @Test
    void catalog_connectionFailure_releasesExecutionSlot() throws Exception {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new SQLException("source down"));
        var service = GraphServiceFixture.create(new ObjectMapper(), state, source, 1, new QueryMetrics(new SimpleMeterRegistry(), 0));
        assertThrows(SQLException.class, () -> service.catalogTables("internal", "graph_demo", "", 1, null));
        assertThrows(SQLException.class, () -> service.catalogColumns("internal", "graph_demo", "people"));
        assertThrows(IllegalArgumentException.class, () -> service.catalogTables("internal", "graph_demo", "", 101, null));
        assertThrows(IllegalArgumentException.class, () -> service.catalogColumns("internal", "graph_demo", ""));
        verify(source, times(2)).getConnection();
    }

    @Test
    void catalog_inFlightRequest_sharesCoreExecutionSlot() throws Exception {
        var source = mock(DataSource.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(source.getConnection()).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new SQLException("test timeout");
            throw new SQLException("test failure");
        });
        var service = GraphServiceFixture.create(new ObjectMapper(), state, source, 1, new QueryMetrics(new SimpleMeterRegistry(), 0));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> assertThrows(SQLException.class, () -> service.catalogTables("internal", "graph_demo", "", 1, null)));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(Query.Busy.class, () -> service.catalogColumns("internal", "graph_demo", "people"));
            } finally {
                release.countDown();
            }
            pending.get(5, TimeUnit.SECONDS);
        }
        verify(source, times(1)).getConnection();
    }
}
