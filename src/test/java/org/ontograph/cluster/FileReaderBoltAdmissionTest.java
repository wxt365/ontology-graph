package org.ontograph.cluster;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.TransientException;
import org.ontograph.bolt.BoltMetrics;
import org.ontograph.bolt.BoltProperties;
import org.ontograph.bolt.BoltServer;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.storage.ReaderAdmissionFixture;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 实际官方Bolt服务与Neo4j驱动，FILE定时检查真实运行；Doris查询使用替身。
 */
class FileReaderBoltAdmissionTest {
    @TempDir
    Path root;

    @Test
    void scheduledFileFailure_rejectsNewRun_preservesAcceptedPull_andVerifiedRepairAllowsExplicitRun() throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        when(service.query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString()))
                .thenReturn(new GraphService.Result(1, List.of("n"), List.of(List.of(1L), List.of(2L), List.of(3L)), false));
        var options = new BoltProperties();
        options.setPort(0);
        options.setDefaultGraph("modern");
        var registry = new SimpleMeterRegistry();
        try (var storage = ReaderAdmissionFixture.file()) {
            var gate = new WorkAdmission(WorkAdmissionTest.disabled(), storage);
            var lifecycle = new StandaloneReaderLifecycle(WorkAdmissionTest.disabled(), storage,
                    new ReaderAdmissionProperties(100, 15000), gate, root);
            var server = new BoltServer(service, options, new BoltMetrics(registry), gate);
            try {
                server.start();
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.port(), AuthTokens.none(),
                        Config.builder().withFetchSize(1).build());
                     var first = driver.session(SessionConfig.forDatabase("modern"));
                     var second = driver.session(SessionConfig.forDatabase("modern"))) {
                    var startup = assertThrows(TransientException.class, () -> second.run("query").consume());
                    assertEquals("Neo.TransientError.General.DatabaseUnavailable", startup.code());
                    verifyNoInteractions(service);
                    lifecycle.ready(StandaloneReaderLifecycleTest.ready(true));
                    var pending = first.run("query");
                    Files.writeString(root.resolve(".metadata-reader-floor"), "{}");
                    FileReaderAdmissionTest.await(() -> gate.state() == WorkAdmission.State.UNAVAILABLE);
                    var unavailable = assertThrows(TransientException.class, () -> second.run("query").consume());
                    assertEquals("Neo.TransientError.General.DatabaseUnavailable", unavailable.code());
                    assertEquals(3, pending.list().size());
                    verify(service, times(1)).query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString());
                    Files.writeString(root.resolve(".metadata-reader-floor"),
                            "{\"format\":1,\"requiredCapabilities\":[\"query-history-expiration-v1\"]}");
                    FileReaderAdmissionTest.await(gate::accepting);
                    assertEquals(3, second.run("query").list().size());
                    verify(service, times(2)).query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString());
                    lifecycle.close();
                    assertThrows(TransientException.class, () -> second.run("query").consume());
                    verify(service, times(2)).query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString());
                }
            } finally {
                lifecycle.close();
                server.stop();
            }
            assertEquals(0, registry.get("ontograph.bolt.connections.active").gauge().value());
            assertEquals(0, registry.get("ontograph.bolt.results.reserved").gauge().value());
            assertEquals(0, registry.get("ontograph.bolt.results.buffered").gauge().value());
        } finally {
            registry.close();
        }
    }
}
