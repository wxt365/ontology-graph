package org.ontograph.observability;

import java.nio.file.Path;
import java.sql.*;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.actuate.health.Status;

import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DorisHealthIndicatorTest {
    @TempDir
    Path state;

    @Test
    void health_validatesDorisAndSelectedDatabase_andAlwaysReleasesJdbcResources() throws Exception {
        var pool = mock(DataSource.class);
        var db = mock(Connection.class);
        var statement = mock(Statement.class);
        var rows = mock(ResultSet.class);
        when(pool.getConnection()).thenReturn(db);
        when(db.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT @@version_comment, DATABASE()")).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString(1)).thenReturn("Apache Doris 4.1.5");
        when(rows.getString(2)).thenReturn("graph_demo");
        var indicator = indicator(pool);
        assertEquals(Status.UP, indicator.health().getStatus());
        when(rows.getString(2)).thenReturn("another_graph");
        assertEquals(Status.DOWN, indicator.health().getStatus());
        when(rows.getString(2)).thenReturn("graph_demo");
        when(rows.getString(1)).thenReturn("MySQL");
        assertEquals(Status.DOWN, indicator.health().getStatus());
        when(rows.getString(1)).thenReturn(null);
        assertEquals(Status.DOWN, indicator.health().getStatus());
        when(rows.getString(1)).thenReturn("Doris");
        when(rows.getString(2)).thenReturn(" ");
        assertEquals(Status.DOWN, indicator.health().getStatus());
        when(rows.next()).thenReturn(false);
        assertEquals(Status.DOWN, indicator.health().getStatus());
        verify(statement, times(6)).setQueryTimeout(5);
        verify(rows, times(6)).close();
        verify(statement, times(6)).close();
        verify(db, times(6)).close();
    }

    @Test
    void health_poolFailures_returnDownWithoutSensitiveDetails() throws Exception {
        var pool = mock(DataSource.class);
        var indicator = indicator(pool);
        when(pool.getConnection()).thenThrow(new SQLException("jdbc:mysql://private-host?password=secret"));
        var health = indicator.health();
        assertEquals(Status.DOWN, health.getStatus());
        assertTrue(health.getDetails().isEmpty());
        doThrow(new IllegalStateException("pool closed")).when(pool).getConnection();
        assertEquals(Status.DOWN, indicator.health().getStatus());
    }

    private DorisHealthIndicator indicator(DataSource pool) throws Exception {
        return new DorisHealthIndicator(GraphServiceFixture.create(new ObjectMapper(), state, pool, 1,
                new QueryMetrics(new SimpleMeterRegistry(), 0)));
    }
}
