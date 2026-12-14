package org.ontograph.security;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;

import static org.junit.jupiter.api.Assertions.*;

class CachedHttpAuthenticationTest {
    static UsernamePasswordAuthenticationToken request(String name, String password) {
        return UsernamePasswordAuthenticationToken.unauthenticated(name, password);
    }

    static Authentication verified(Authentication value) {
        if (!value.getName().equals("app") || !"secret".equals(value.getCredentials()))
            throw new BadCredentialsException("拒绝");
        var user = User.withUsername(value.getName()).password("").roles("SERVICE").build();
        return UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
    }

    @Test
    void cache_successOnlyUsesFreshTokensAndRequestDetailsAndExpires() {
        var count = new AtomicInteger();
        var now = new AtomicLong();
        var registry = new SimpleMeterRegistry();
        var manager = new CachedHttpAuthentication(value -> {
            count.incrementAndGet();
            return verified(value);
        }, 10, registry, now::get);
        var first = manager.authenticate(request("app", "secret"));
        var current = request("app", "secret");
        current.setDetails("本次请求");
        var second = manager.authenticate(current);
        assertNotSame(first, second);
        assertNotSame(first.getPrincipal(), second.getPrincipal());
        assertNull(second.getCredentials());
        assertEquals("本次请求", second.getDetails());
        assertNull(first.getDetails());
        assertEquals(1, count.get());
        for (var wrong : new Authentication[]{request("App", "secret"), request("app", "wrong"), request("other", "secret")})
            assertThrows(BadCredentialsException.class, () -> manager.authenticate(wrong));
        manager.authenticate(request("app", "secret"));
        assertEquals(4, count.get());
        now.set(10_000_000);
        manager.authenticate(request("app", "secret"));
        assertEquals(5, count.get());
        assertEquals(2, registry.get("ontograph.http.authentication").tag("outcome", "cached").counter().count());
        assertEquals(3, registry.get("ontograph.http.authentication").tag("outcome", "rejected").counter().count());
    }

    @Test
    void cache_parallelSuccessVerifiesOnceAndNewInstanceHasNoPriorCache() throws Exception {
        var count = new AtomicInteger();
        AuthenticationManager delegate = value -> {
            count.incrementAndGet();
            return verified(value);
        };
        var manager = new CachedHttpAuthentication(delegate, 60000, new SimpleMeterRegistry());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new java.util.ArrayList<Future<Authentication>>();
            for (int i = 0; i < 16; i++)
                tasks.add(executor.submit(() -> manager.authenticate(request("app", "secret"))));
            var identities = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Authentication, Boolean>());
            for (var task : tasks) identities.add(task.get(3, TimeUnit.SECONDS));
            assertEquals(16, identities.size());
            assertEquals(1, count.get());
        }
        new CachedHttpAuthentication(delegate, 60000, new SimpleMeterRegistry()).authenticate(request("app", "secret"));
        assertEquals(2, count.get());
    }

    @Test
    void cache_warmSuccessDoesNotWaitForBlockedWrongCredential() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        AuthenticationManager delegate = value -> {
            if ("wrong".equals(value.getCredentials())) {
                entered.countDown();
                try {
                    if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("测试等待超时");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
            }
            return verified(value);
        };
        var manager = new CachedHttpAuthentication(delegate, 60000, new SimpleMeterRegistry());
        manager.authenticate(request("app", "secret"));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var wrong = executor.submit(() -> manager.authenticate(request("app", "wrong")));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertTrue(executor.submit(() -> manager.authenticate(request("app", "secret"))).get(1, TimeUnit.SECONDS).isAuthenticated());
            } finally {
                release.countDown();
            }
            assertInstanceOf(BadCredentialsException.class, assertThrows(ExecutionException.class, () -> wrong.get(2, TimeUnit.SECONDS)).getCause());
        }
    }

    @Test
    void disabledCacheVerifiesEachRequestAndBoundsRejectInvalidConfiguration() {
        var count = new AtomicInteger();
        AuthenticationManager delegate = value -> {
            count.incrementAndGet();
            return verified(value);
        };
        var manager = new CachedHttpAuthentication(delegate, 0, new SimpleMeterRegistry());
        manager.authenticate(request("app", "secret"));
        manager.authenticate(request("app", "secret"));
        assertEquals(2, count.get());
        for (long ttl : new long[]{-1, 60001})
            assertThrows(IllegalArgumentException.class, () -> new CachedHttpAuthentication(delegate, ttl, new SimpleMeterRegistry()));
    }
}
