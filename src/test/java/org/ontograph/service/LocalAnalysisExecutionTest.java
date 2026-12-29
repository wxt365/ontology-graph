package org.ontograph.service;

import org.ontograph.GraphFixtures;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.analysis.LocalAnalysisLimits;
import org.ontograph.executor.frontier.*;
import org.ontograph.executor.sql.Query;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryMetrics;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalAnalysisExecutionTest {
    @Test
    void query_rejectBeforeBorrowingAndReleaseAdmissionOnEveryFailure() throws Exception {
        var schema = new Schema(Map.of("P", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of())),
                Map.of("R", GraphFixtures.mapping("links", "id", "P", "P", "src", "dst", Map.of())));
        var published = new GraphService.PublishedSchema(1, schema, "g");
        var endpoint = Map.of("elementId", ElementLookup.scope("g") + GraphValue.elementId(false, "P", "a"));
        var source = mock(DataSource.class);
        var semaphore = new Semaphore(1);
        var registry = new SimpleMeterRegistry();
        try {
            var execution = new DorisQueryExecution(source, new QueryAdmission(semaphore, QueryAdmissionLimits.IMMEDIATE),
                    new QueryMetrics(registry, 0), TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT,
                    QueryResultLimits.DEFAULT, null, ReachabilityLimits.DEFAULT, WeightedShortestPathLimits.DEFAULT,
                    new LocalAnalysisLimits(1, 2, 10, 10, 10000));
            for (String procedure : List.of("jaccard", "cycleDetection")) {
                var options = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 2, "relationshipTypes", List.of("R")));
                if (procedure.equals("jaccard")) {
                    options.put("direction", "OUT"); options.put("pairs", List.of(Map.of("left", endpoint, "right", endpoint)));
                } else options.put("vertices", List.of(endpoint));
                String call = "CALL algo." + procedure + "($options)";
                assertThrows(MetadataFailure.class, () -> execution.query(published, call, Map.of("options", options), new QueryCancellation(), null));
                assertEquals(1, semaphore.availablePermits());
                options.put("mappingVersion", 1);
                var large = new LinkedHashMap<>(options);
                if (procedure.equals("jaccard")) large.put("pairs", Collections.nCopies(2, Map.of("left", endpoint, "right", endpoint)));
                else large.put("vertices", Collections.nCopies(3, endpoint));
                assertThrows(Query.TraversalLimit.class, () -> execution.query(published, call, Map.of("options", large), new QueryCancellation(), null));
                verifyNoInteractions(source);
                doThrow(new SQLException("受控借连接失败")).when(source).getConnection();
                assertThrows(SQLException.class, () -> execution.query(published, call, Map.of("options", options), new QueryCancellation(), null));
                assertEquals(1, semaphore.availablePermits());
                var cancelled = new QueryCancellation(); cancelled.cancel();
                assertThrows(QueryCancellation.Cancelled.class, () -> execution.query(published, call, Map.of("options", options), cancelled, null));
                assertEquals(1, semaphore.availablePermits());
                clearInvocations(source);
            }
            assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
        } finally { registry.close(); }
    }
}
