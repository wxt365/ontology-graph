package org.ontograph.metadata.storage;

import java.sql.SQLTransientConnectionException;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.observability.MetadataHealthIndicator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MetadataStorageTest {
    @Test
    void configuration_fileModeNeedsNoDatabaseAndDoesNotCreateDorisDataSourceBean() {
        new ApplicationContextRunner().withUserConfiguration(MetadataStorage.class).run(context -> {
            assertNull(context.getStartupFailure());
            assertNull(context.getBean(MetadataStorage.class).database());
            assertTrue(context.getBeansOfType(DataSource.class).isEmpty());
            assertEquals("UP", new MetadataHealthIndicator(context.getBean(MetadataStorage.class)).health().getStatus().getCode());
        });
    }

    @Test
    void configuration_invalidModeAndMissingConnectionFailAtStartup() {
        for (String mode : new String[]{"UNKNOWN", "POSTGRESQL", "MYSQL"}) {
            new ApplicationContextRunner().withUserConfiguration(MetadataStorage.class)
                    .withPropertyValues("graph.metadata.mode=" + mode).run(context -> assertNotNull(context.getStartupFailure()));
        }
    }

    @Test
    void database_unavailableIsExplicitAndDoesNotExposeCredentials() throws Exception {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new SQLTransientConnectionException("private password=secret"));
        var database = new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 1);
        var failure = assertThrows(MetadataFailure.class, () -> database.read("example.json", 100));
        assertEquals(MetadataFailure.Reason.STORE_UNAVAILABLE, failure.reason());
        assertFalse(failure.getMessage().contains("secret"));
    }
}
