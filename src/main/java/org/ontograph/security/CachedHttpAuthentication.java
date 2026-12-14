package org.ontograph.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;

/**
 * 单服务账号的短期成功认证缓存。只保存实例随机HMAC及截止时间，不保存原文、密码散列或可变认证对象。
 */
final class CachedHttpAuthentication implements AuthenticationManager {
    private final AuthenticationManager delegate;
    private final long ttlNanos;
    private final LongSupplier clock;
    private final SecretKeySpec secret;
    private final Counter hits;
    private final Counter verified;
    private final Counter rejected;
    private final Timer elapsed;
    private final Timer cpu;
    private static final java.lang.management.ThreadMXBean THREADS = java.lang.management.ManagementFactory.getThreadMXBean();

    private record Accepted(byte[] digest, long expires) {
    }

    private volatile Accepted accepted;

    CachedHttpAuthentication(AuthenticationManager delegate, long ttlMillis, MeterRegistry registry) {
        this(delegate, ttlMillis, registry, System::nanoTime);
    }

    CachedHttpAuthentication(AuthenticationManager delegate, long ttlMillis, MeterRegistry registry, LongSupplier clock) {
        if (ttlMillis < 0 || ttlMillis > 60_000)
            throw new IllegalArgumentException("HTTP认证缓存期限必须为0到60000毫秒");
        this.delegate = delegate;
        this.ttlNanos = Duration.ofMillis(ttlMillis).toNanos();
        this.clock = clock;
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secret = new SecretKeySpec(key, "HmacSHA256");
        Arrays.fill(key, (byte) 0);
        hits = registry.counter("ontograph.http.authentication", "outcome", "cached");
        verified = registry.counter("ontograph.http.authentication", "outcome", "verified");
        rejected = registry.counter("ontograph.http.authentication", "outcome", "rejected");
        elapsed = registry.timer("ontograph.http.authentication.duration");
        cpu = registry.timer("ontograph.http.authentication.cpu");
    }

    @Override
    public Authentication authenticate(Authentication request) {
        long started = System.nanoTime();
        long cpuStarted = THREADS.isCurrentThreadCpuTimeSupported() ? THREADS.getCurrentThreadCpuTime() : -1;
        try {
            return authenticateCredential(request);
        } catch (org.springframework.security.core.AuthenticationException error) {
            rejected.increment();
            throw error;
        } finally {
            elapsed.record(System.nanoTime() - started, java.util.concurrent.TimeUnit.NANOSECONDS);
            if (cpuStarted >= 0)
                cpu.record(Math.max(0, THREADS.getCurrentThreadCpuTime() - cpuStarted), java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    private Authentication authenticateCredential(Authentication request) {
        // 仅缓存Basic的用户名/密码令牌；其他认证方式仍执行原ProviderManager合同。
        if (ttlNanos == 0 || !(request instanceof UsernamePasswordAuthenticationToken)
                || request.isAuthenticated() || !(request.getCredentials() instanceof String password))
            return verify(request);
        byte[] digest = digest(request.getName(), password);
        try {
            // 热命中不等待其他请求的BCrypt，错误凭据不能阻塞已确认账号。
            if (matches(digest)) return cached(request);
            // 冷成功凭据单飞；容量固定为1，不缓存失败。
            synchronized (this) {
                if (matches(digest)) return cached(request);
                var result = verify(request);
                if (result != null && result.isAuthenticated())
                    accepted = new Accepted(digest.clone(), clock.getAsLong() + ttlNanos);
                return result;
            }
        } finally {
            Arrays.fill(digest, (byte) 0);
        }
    }

    private boolean matches(byte[] digest) {
        var entry = accepted;
        return entry != null && clock.getAsLong() - entry.expires() < 0 && MessageDigest.isEqual(entry.digest(), digest);
    }

    private Authentication cached(Authentication request) {
        hits.increment();
        var user = User.withUsername(request.getName()).password("").roles("SERVICE").build();
        var response = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
        response.setDetails(request.getDetails());
        return response;
    }

    private Authentication verify(Authentication request) {
        var result = delegate.authenticate(request);
        verified.increment();
        return result;
    }

    private byte[] digest(String username, String password) {
        byte[] user = username.getBytes(StandardCharsets.UTF_8), value = password.getBytes(StandardCharsets.UTF_8);
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(user.length).array());
            mac.update(user);
            return mac.doFinal(value);
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException("HTTP认证摘要不可用", error);
        } finally {
            Arrays.fill(user, (byte) 0);
            Arrays.fill(value, (byte) 0);
        }
    }
}
