package org.ontograph.service;

import java.util.*;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.ontograph.ReachabilityFixture;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.observability.QueryMetrics;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReachabilityAssetInspectionTest {
    @Test
    void inspection_versionBudgetAndCancelledInputsFailBeforeBorrowingAndReleaseAdmission() throws Exception {
        var fixture = new ReachabilityFixture();
        var published = new GraphService.PublishedSchema(1, fixture.schema, "impact");
        var source = mock(DataSource.class);
        var semaphore = new Semaphore(1);
        var registry = new SimpleMeterRegistry();
        try {
            var inspection = new QueryBindingInspectionService(source,
                    new QueryAdmission(semaphore, QueryAdmissionLimits.IMMEDIATE),
                    new DorisMetadataExecution(source, semaphore, new QueryMetrics(registry, 0).metadata()),
                    TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, QueryResultLimits.DEFAULT,
                    new ReachabilityLimits(1, 100000, 100000, 512, 5000));
            var content = new QueryAssets.Content("影响", null, "CALL algo.reachability($options)",
                    Map.of("options", new QueryAssets.Parameter(QueryAssets.Type.REACHABILITY_OPTIONS, true, "{}")));
            var options = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 2,
                    "sources", List.of(Map.of("elementId", fixture.id("s1"))), "direction", "OUT", "maxHops", 1));
            assertThrows(IllegalArgumentException.class, () -> inspection.validateAsset(published, content, Map.of("options", options)));
            options.put("mappingVersion", 1);
            options.put("sources", List.of(Map.of("elementId", fixture.id("s1")), Map.of("elementId", fixture.id("s1"))));
            assertThrows(IllegalArgumentException.class, () -> inspection.validateAsset(published, content, Map.of("options", options)));
            var cancelled = new QueryCancellation();
            cancelled.cancel();
            assertThrows(QueryCancellation.Cancelled.class, () -> inspection.validateAsset(published, content,
                    Map.of("options", options), cancelled));
            assertEquals(1, semaphore.availablePermits());
            verifyNoInteractions(source);
        } finally { registry.close(); }
    }
}
