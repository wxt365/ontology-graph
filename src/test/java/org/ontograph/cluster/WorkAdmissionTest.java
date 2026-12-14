package org.ontograph.cluster;

import java.net.URI;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorkAdmissionTest {
    static ClusterProperties disabled() {
        return new ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8);
    }

    @Test
    void admission_singleNodeIsReadyAndDrainPreservesExistingChannel() {
        var gate = new WorkAdmission(disabled());
        assertTrue(gate.accepting());
        gate.drain();
        assertFalse(gate.accepting());
        assertTrue(gate.existingReachable());
        gate.stop();
        assertFalse(gate.existingReachable());
    }

    @Test
    void properties_untrustedRoutesAndInvalidBudgetsFailBeforeOpeningPorts() {
        for (String address : new String[]{"http://user:secret@127.0.0.1:8080", "http://127.0.0.1:8080/private", "http://127.0.0.1:8080?x=1", "http://127.0.0.1", "file:///tmp/route"}) {
            assertThrows(IllegalArgumentException.class, () -> new ClusterProperties(true, "a", Map.of("a", URI.create(address), "b", URI.create("http://127.0.0.1:8082")), 1000, 15000, 3600000, 60000, 60000, 8));
        }
        assertThrows(IllegalArgumentException.class, () -> new ClusterProperties(true, "a", Map.of("a", URI.create("http://127.0.0.1:8080")), 1000, 15000, 3600000, 60000, 60000, 8));
    }

    @Test
    void lease_delayedAcknowledgementAndSuspendCannotExtendAdmission() {
        var properties = new ClusterProperties(true, "a", Map.of("a", URI.create("http://127.0.0.1:8080"), "b", URI.create("http://127.0.0.1:8082")), 1000, 15000, 3600000, 60000, 60000, 8);
        var gate = new WorkAdmission(properties);
        gate.renewAt(WorkAdmission.State.READY, 100, System.nanoTime() - 1000000000, System.currentTimeMillis());
        assertFalse(gate.accepting());
        gate.renewAt(WorkAdmission.State.READY, 100, System.nanoTime(), System.currentTimeMillis() - 1000);
        assertFalse(gate.accepting());
        gate.renew(WorkAdmission.State.READY, 15000);
        assertTrue(gate.accepting());
    }

    @Test
    void stopping_lateRenewDrainOrFailureCannotReviveAdmission() {
        var gate = new WorkAdmission(disabled());
        gate.stop();
        gate.renew(WorkAdmission.State.READY, 15000);
        gate.drain();
        gate.unavailable();
        assertEquals(WorkAdmission.State.STOPPING, gate.state());
        assertFalse(gate.accepting());
        assertFalse(gate.existingReachable());
    }
}
