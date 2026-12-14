package org.ontograph.metadata.storage;

import java.util.*;
import java.util.concurrent.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.ontograph.cluster.ClusterFailure;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class ClusterRepositoryTest {
    MetadataTestSupport a, b;
    ClusterRepository first, second;
    String name, instance, graph, id;

    @BeforeEach
    void open() throws Exception {
        a = new MetadataTestSupport();
        b = new MetadataTestSupport();
        first = new ClusterRepository(a.database);
        second = new ClusterRepository(b.database);
        first.verify();
        name = MetadataTestSupport.graph();
        graph = MetadataTestSupport.graph();
        instance = UUID.randomUUID().toString();
        id = UUID.randomUUID().toString();
        first.register(name, instance, 15000);
    }

    @AfterEach
    void close() {
        b.close();
        a.close();
    }

    String path() {
        return "/graphs/" + graph + "/query";
    }

    @Test
    void members_liveGenerationCannotBeReplacedAndDrainingOwnerRemainsReachable() throws Exception {
        assertEquals(instance, second.node(instance).instance());
        assertTrue(second.node(instance).live());
        assertEquals("CLUSTER_NODE_IN_USE", assertThrows(ClusterFailure.class, () -> second.register(name, UUID.randomUUID().toString(), 15000)).code());
        var owner = first.claim("reader", graph, id, path(), instance, 60000);
        first.heartbeat(name, instance, "DRAINING", 15000);
        assertTrue(second.readyNodes().stream().noneMatch(node -> node.instance().equals(instance)));
        assertEquals(owner, second.claim("reader", graph, id, path(), UUID.randomUUID().toString(), 60000));
        assertEquals("DRAINING", second.node(instance).state());
        assertEquals("CLUSTER_NOT_ACCEPTING", assertThrows(ClusterFailure.class, () -> second.claim("reader", graph, UUID.randomUUID().toString(), path(), instance, 60000)).code());
    }

    @Test
    void ownership_concurrentCandidatesProduceOneOwnerAndNeverRebindPath() throws Exception {
        String peer = UUID.randomUUID().toString();
        second.register(MetadataTestSupport.graph(), peer, 15000);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CountDownLatch(1);
            var left = executor.submit(() -> {
                gate.await();
                return first.claim("人员账号", graph, id, path(), instance, 60000);
            });
            var right = executor.submit(() -> {
                gate.await();
                return second.claim("人员账号", graph, id, path(), peer, 60000);
            });
            gate.countDown();
            assertEquals(left.get(5, TimeUnit.SECONDS), right.get(5, TimeUnit.SECONDS));
        }
        var selected = second.find("人员账号", graph, id);
        assertNotNull(selected);
        assertEquals("EXECUTION_CONFLICT", assertThrows(ClusterFailure.class, () -> first.claim("人员账号", graph, id, path() + "/different", instance, 60000)).code());
        assertEquals(selected, first.find("人员账号", graph, id));
        assertNull(first.find("other", graph, id));
    }

    @Test
    void restart_newGenerationFencesOldHeartbeatAndDoesNotInheritOldExecution() throws Exception {
        first.claim("reader", graph, id, path(), instance, 60000);
        expireNode();
        String newer = UUID.randomUUID().toString();
        second.register(name, newer, 15000);
        assertNull(first.node(instance));
        assertEquals(newer, first.node(newer).instance());
        assertEquals("CLUSTER_INSTANCE_FENCED", assertThrows(ClusterFailure.class, () -> first.heartbeat(name, instance, "READY", 15000)).code());
        assertEquals(instance, second.claim("reader", graph, id, path(), newer, 60000).instance());
    }

    @Test
    void retention_refreshKeepsTrackedOwnerAndExpiredRowsAreBoundedlyRemoved() throws Exception {
        first.claim("reader", graph, id, path(), instance, 60000);
        expireOwner();
        assertFalse(second.find("reader", graph, id).live());
        assertEquals("EXECUTION_OWNER_UNAVAILABLE", assertThrows(ClusterFailure.class, () -> second.claim("reader", graph, id, path(), instance, 60000)).code());
        first.refresh(instance, List.of(new ClusterRepository.Lease("reader", graph, id)), 60000);
        assertTrue(second.find("reader", graph, id).live());
        assertTrue(first.cleanup() <= 1000);
        assertNotNull(second.find("reader", graph, id));
        expireOwner();
        int removed = second.cleanup();
        assertTrue(removed >= 1 && removed <= 1000);
        assertNull(first.find("reader", graph, id));
    }

    @Test
    void ownership_subjectGraphAndIdScopeAreIndependent() throws Exception {
        first.claim("first", graph, id, path(), instance, 60000);
        first.claim("second", graph, id, path(), instance, 60000);
        String other = MetadataTestSupport.graph();
        String otherPath = "/graphs/" + other + "/query";
        second.claim("first", other, id, otherPath, instance, 60000);
        assertEquals(otherPath, first.find("first", other, id).path());
        assertEquals(path(), first.find("second", graph, id).path());
    }

    @Test
    void reservation_confirmationIsIdempotentAndBoundToOriginalGeneration() throws Exception {
        assertFalse(first.claim("reader", graph, id, path(), instance, 60000).reserved());
        assertThrows(ClusterFailure.class, () -> second.confirm("reader", graph, id, UUID.randomUUID().toString()));
        first.confirm("reader", graph, id, instance);
        second.confirm("reader", graph, id, instance);
        assertTrue(second.find("reader", graph, id).reserved());
    }

    @Test
    void refresh_sameUuidInAnotherScopeDoesNotExtendExpiredOwner() throws Exception {
        first.claim("active", graph, id, path(), instance, 60000);
        first.claim("expired", graph, id, path(), instance, 60000);
        expireOwner();
        first.refresh(instance, List.of(new ClusterRepository.Lease("active", graph, id)), 60000);
        assertTrue(second.find("active", graph, id).live());
        assertFalse(second.find("expired", graph, id).live());
    }

    private String past() {
        return a.database.dialect() == MetadataDatabase.Dialect.POSTGRESQL ? "CURRENT_TIMESTAMP-INTERVAL '1 hour'" : "TIMESTAMPADD(HOUR,-1,CURRENT_TIMESTAMP(3))";
    }

    private void expireNode() throws Exception {
        a.database.clusterTransaction(db -> {
            try (var stmt = a.database.statement(db, "UPDATE og_cluster_node SET lease_until=" + past() + " WHERE instance_id=?")) {
                stmt.setString(1, instance);
                stmt.executeUpdate();
            }
            return null;
        });
    }

    private void expireOwner() throws Exception {
        a.database.clusterTransaction(db -> {
            try (var stmt = a.database.statement(db, "UPDATE og_execution_owner SET expires_at=" + past() + " WHERE instance_id=?")) {
                stmt.setString(1, instance);
                stmt.executeUpdate();
            }
            return null;
        });
    }
}
