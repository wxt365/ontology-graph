package org.ontograph.service;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.quality.DataQuality;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GraphServiceValidationTest {
    @TempDir
    Path state;
    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    @Test
    void query_cancelledBeforeStart_neverBorrowsConnection() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, new QueryMetrics(registry, 0));
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        var cancellation = new QueryCancellation();
        cancellation.cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> service.query(published,
                "MATCH (n:person) RETURN n.name", Map.of(), cancellation));
        verifyNoInteractions(pool);
    }

    @Test
    void checkQuality_invalidScopeOrCancelled_neverBorrowsConnection() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, new QueryMetrics(registry, 0));
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        assertThrows(IllegalArgumentException.class, () -> service.checkQuality(published, null));
        for (var options : List.of(new DataQuality.Options(List.of("missing"), List.of(), null, 5000, 1, 128),
                new DataQuality.Options(null, null, null, 5000, 1, 1)))
            assertThrows(IllegalArgumentException.class, () -> service.checkQuality(published, options));
        var cancellation = new QueryCancellation();
        cancellation.cancel();
        var options = new DataQuality.Options(null, null, null, 5000, 1, 128);
        assertThrows(QueryCancellation.Cancelled.class, () -> service.checkQuality(published, options, cancellation));
        verifyNoInteractions(pool);
    }

    @Test
    void checkQuality_sharesQueryCapacityAndReturnsPermitAfterConnectionFailure() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, new QueryMetrics(registry, 0));
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        var options = new DataQuality.Options(null, null, null, 5000, 1, 128);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(pool.getConnection()).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new SQLException("测试等待超时");
            throw new SQLException("借连接失败");
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var pending = executor.submit(() -> service.checkQuality(published, options));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(Query.Busy.class, () -> service.query(published, "MATCH (n:person) RETURN count(*)", Map.of()));
                assertThrows(Query.Busy.class, () -> service.checkQuality(published, options));
                verify(pool, times(1)).getConnection();
                release.countDown();
                assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class,
                        () -> pending.get(5, TimeUnit.SECONDS)).getCause());
                assertThrows(SQLException.class, () -> service.checkQuality(published, options));
                verify(pool, times(2)).getConnection();
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void query_fullCapacity_rejectsBeforePoolAndReleasesPermitOnFailure() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, new QueryMetrics(registry, 0));
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        String cypher = "MATCH (p:person) RETURN p.name";
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(pool.getConnection()).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new SQLException("测试等待超时");
            throw new SQLException("连接获取失败");
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var pending = executor.submit(() -> service.query(published, cypher, Map.of()));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertThrows(Query.Busy.class, () -> service.query(published, cypher, Map.of()));
            verify(pool, times(1)).getConnection();
            assertEquals(1, registry.get("ontograph.query.inflight").gauge().value());
            assertEquals(1, registry.get("ontograph.query.duration").tag("outcome", "busy").timer().count());
            release.countDown();
            assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class,
                    () -> pending.get(5, TimeUnit.SECONDS)).getCause());
            // 上一次异常必须归还额度，后续请求能够再次进入连接池。
            assertThrows(SQLException.class, () -> service.query(published, cypher, Map.of()));
            verify(pool, times(2)).getConnection();
            assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
            assertEquals(2, registry.get("ontograph.query.duration").tag("outcome", "doris_error").timer().count());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void publish_invalidGraph_neverBorrowsConnection() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 8, new QueryMetrics(registry, 0));
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        for (String graph : Arrays.asList(null, "../outside", "a/b", ""))
            assertThrows(IllegalArgumentException.class, () -> service.publish(graph, schema));
        verifyNoInteractions(pool);
    }

    @Test
    void publish_invalidSchema_neverBorrowsConnection() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 8, new QueryMetrics(registry, 0));
        var invalid = new Schema(Map.of("Person", GraphFixtures.mapping("people", null, null, null, null, null, Map.of())),
                Map.of());
        var error = assertThrows(IllegalArgumentException.class, () -> service.publish("test", invalid));
        assertTrue(error.getMessage().contains("vertices.Person.id"));
        verifyNoInteractions(pool);
    }

    @Test
    void query_invalidSyntaxReferencesAndParameters_neverBorrowsConnection() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 8, new QueryMetrics(registry, 0));
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        for (String cypher : List.of("", " ", "CREATE (n)", "MATCH (n:Unknown) RETURN n.name",
                "MATCH (n:person) RETURN n.typo", "MATCH (n:person) RETURN missing.name",
                "MATCH (n:person {name:$missing}) RETURN n.name",
                "MATCH (n) RETURN count(n); MATCH (n) RETURN count(n)", "x".repeat(65537))) {
            assertThrows(IllegalArgumentException.class, () -> service.query(published, cypher, Map.of()), cypher);
        }
        String query = "MATCH (p:person {name:$name}) RETURN p.name";
        for (Object value : List.of(List.of("marko"), Map.of("x", "y"), true, Double.NaN, Float.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException.class, () -> service.query(published, query, Map.of("name", value)));
        }
        Map<String, Object> nullValue = new HashMap<>();
        nullValue.put("name", null);
        assertThrows(IllegalArgumentException.class, () -> service.query(published, query, nullValue));
        assertThrows(IllegalArgumentException.class, () -> service.query(published, query, Map.of("$name", "marko")));
        assertThrows(IllegalArgumentException.class, () -> service.query(published, null, Map.of()));
        verifyNoInteractions(pool);
    }

    @Test
    void metadata_invalidOrStalePreconditionsAndHistoricalReads_neverBorrowConnection() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, new QueryMetrics(registry, 0));
        var schema = MappingVersionsTest.schema("name");
        java.nio.file.Files.write(state.resolve("example.json"), new ObjectMapper().writeValueAsBytes(new MappingStore.Published(2, schema)));
        assertEquals(2, service.schemaVersion("example", 2).version());
        assertEquals(List.of(new org.ontograph.api.vo.response.SchemaVersionsResponse.Version(2, true)),
                service.schemaVersions("example", null, 20).versions());
        assertEquals(MetadataFailure.Reason.VERSION_CONFLICT,
                assertThrows(MetadataFailure.class, () -> service.publish("example", schema, 1L)).reason());
        assertEquals(MetadataFailure.Reason.VERSION_CONFLICT,
                assertThrows(MetadataFailure.class, () -> service.rollback("example", 2, 1)).reason());
        assertEquals(MetadataFailure.Reason.GRAPH_NOT_FOUND,
                assertThrows(MetadataFailure.class, () -> service.rollback("absent", 1, 1)).reason());
        assertEquals(MetadataFailure.Reason.VERSION_NOT_FOUND,
                assertThrows(MetadataFailure.class, () -> service.rollback("example", 1, 2)).reason());
        assertThrows(IllegalArgumentException.class, () -> service.rollback("example", 2, 0));
        assertThrows(IllegalArgumentException.class, () -> service.publish("example", schema, -1L));
        verifyNoInteractions(pool);
    }

    @Test
    void metadata_sharesQueryCapacity_andConnectionFailureReleasesPermit() throws Exception {
        var pool = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, new QueryMetrics(registry, 0));
        var schema = MappingVersionsTest.schema("name");
        java.nio.file.Files.write(state.resolve("example.json"), new ObjectMapper().writeValueAsBytes(new MappingStore.Published(1, schema)));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(pool.getConnection()).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new SQLException("测试等待超时");
            throw new SQLException("连接失败");
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var pending = executor.submit(() -> service.query(new GraphService.PublishedSchema(1, schema), "MATCH (n:V) RETURN n.name", Map.of()));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(Query.Busy.class, () -> service.publish("example", schema, 1L));
                assertThrows(Query.Busy.class, () -> service.rollback("example", 1, 1));
                verify(pool, times(1)).getConnection();
                release.countDown();
                assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS)).getCause());
                assertThrows(SQLException.class, () -> service.publish("example", schema, 1L));
                assertThrows(SQLException.class, () -> service.rollback("example", 1, 1));
                verify(pool, times(3)).getConnection();
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }
    }
}
