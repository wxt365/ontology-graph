package org.ontograph;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DorisRequestDiagnosticsTest {
    private final HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1/"))
            .timeout(java.time.Duration.ofSeconds(15)).build();

    @Test
    void observe_slowRequest_samplesWhileLiveAndSendsOnlyOnce() throws Exception {
        var client = mock(HttpClient.class);
        var response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        var sampled = new CountDownLatch(1);
        var reason = new AtomicReference<String>();
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            assertTrue(sampled.await(2, TimeUnit.SECONDS));
            return response;
        });
        var actual = DorisRequestDiagnostics.observe(client, request, 1, event -> {
            reason.set(event);
            sampled.countDown();
        });
        assertSame(response, actual);
        assertEquals("slow", reason.get());
        verify(client).send(same(request), any(HttpResponse.BodyHandler.class));
        assertEquals(java.time.Duration.ofSeconds(15), request.timeout().orElseThrow());
    }

    @Test
    void observe_diagnosticFailure_preservesOriginalIoFailureWithoutRetry() throws Exception {
        var client = mock(HttpClient.class);
        var original = new HttpTimeoutException("原请求超时");
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenThrow(original);
        assertSame(original, assertThrows(IOException.class,
                () -> DorisRequestDiagnostics.observe(client, request, 60_000, reason -> {
                    assertEquals("HttpTimeoutException", reason);
                    throw new IllegalStateException("诊断不可用");
                })));
        verify(client).send(same(request), any(HttpResponse.BodyHandler.class));
    }
}
