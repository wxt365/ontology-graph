package org.ontograph.service;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.ontograph.ReachabilityFixture;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.observability.QueryMetrics;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReachabilityExecutionTest {
    @Test
    void query_compileVersionAcquireFailuresAndCancellation_releaseSharedAdmission() throws Exception {
        var fixture = new ReachabilityFixture();
        var published = new GraphService.PublishedSchema(1, fixture.schema, "impact");
        var source = mock(DataSource.class);
        var semaphore = new Semaphore(1);
        var registry = new SimpleMeterRegistry();
        try {
            var execution = new DorisQueryExecution(source, semaphore, new QueryMetrics(registry, 0),
                    TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, QueryResultLimits.DEFAULT, null);
            var options = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 2,
                    "sources", List.of(Map.of("elementId", fixture.id("s1"))), "direction", "OUT", "maxHops", 1));
            var error = assertThrows(MetadataFailure.class, () -> execution.query(published, "CALL algo.reachability($options)",
                    Map.of("options", options), new QueryCancellation(), null));
            assertEquals(MetadataFailure.Reason.VERSION_CONFLICT, error.reason());
            assertEquals(1, semaphore.availablePermits());
            assertThrows(IllegalArgumentException.class, () -> execution.query(published, "CALL algo.unknown($options)",
                    Map.of("options", options), new QueryCancellation(), null));
            verifyNoInteractions(source);
            options.put("mappingVersion", 1);
            when(source.getConnection()).thenThrow(new SQLException("受控借连接失败"));
            for (int i = 0; i < 2; i++) {
                assertThrows(SQLException.class, () -> execution.query(published, "CALL algo.reachability($options)",
                        Map.of("options", options), new QueryCancellation(), null));
                assertEquals(1, semaphore.availablePermits());
            }
            var cancellation = new QueryCancellation(); cancellation.cancel();
            assertThrows(QueryCancellation.Cancelled.class, () -> execution.query(published, "CALL algo.reachability($options)",
                    Map.of("options", options), cancellation, null));
            verify(source, times(2)).getConnection();
            assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
        } finally { registry.close(); }
    }
}
