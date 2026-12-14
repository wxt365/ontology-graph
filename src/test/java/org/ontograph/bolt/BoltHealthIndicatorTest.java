package org.ontograph.bolt;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoltHealthIndicatorTest {
    @Test
    void health_disabledConnector_isReadyWithoutOpeningSocketOrAccessingDoris() {
        var properties = new BoltProperties();
        var service = mock(org.ontograph.service.GraphService.class);
        var server = new BoltServer(service, properties);
        var indicator = new BoltHealthIndicator(server, properties);
        assertEquals(Status.DOWN, indicator.health().getStatus());
        properties.setEnabled(false);
        assertEquals(Status.UP, indicator.health().getStatus());
        verifyNoInteractions(service);
    }
}
