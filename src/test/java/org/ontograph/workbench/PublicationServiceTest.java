package org.ontograph.workbench;

import java.nio.file.Path;
import java.sql.SQLException;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicationServiceTest {
    @TempDir
    Path state;

    @Test
    void publishModel_successfulRetryBypassesUnavailableDorisPool() throws Exception {
        var dataSource = mock(DataSource.class);
        var db = MappingVersionsTest.metadata();
        when(dataSource.getConnection()).thenReturn(db);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, dataSource, 1, new QueryMetrics(new SimpleMeterRegistry(), 0));
        var request = new SchemaPublication("00000000-0000-4000-8000-000000000001", "a".repeat(64), 0);
        assertEquals(1, service.publishModel("example", MappingVersionsTest.schema("a"), request).version());
        when(dataSource.getConnection()).thenThrow(new SQLException("数据库已不可用"));
        assertEquals(1, service.publishModel("example", MappingVersionsTest.schema("a"), request).version());
        verify(dataSource, times(1)).getConnection();
        verify(db).close();
    }
}
