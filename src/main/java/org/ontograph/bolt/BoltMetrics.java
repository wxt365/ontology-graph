package org.ontograph.bolt;

import io.micrometer.core.instrument.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.*;

/**
 * 按资源租约计数，关闭、丢弃和异常释放均幂等；指标不使用连接、图或用户作标签。
 */
@Component
public final class BoltMetrics {
    static final BoltMetrics NONE = new BoltMetrics();
    private final AtomicInteger connections = new AtomicInteger(), unauthenticated = new AtomicInteger();
    private final AtomicInteger reserved = new AtomicInteger(), buffered = new AtomicInteger();
    private final AtomicLong rows = new AtomicLong();
    private final Counter admitted, rejectedConnections, rejectedResults;

    private BoltMetrics() {
        admitted = null;
        rejectedConnections = null;
        rejectedResults = null;
    }

    @Autowired
    public BoltMetrics(MeterRegistry registry) {
        Gauge.builder("ontograph.bolt.connections.active", connections, AtomicInteger::get).register(registry);
        Gauge.builder("ontograph.bolt.connections.unauthenticated", unauthenticated, AtomicInteger::get).register(registry);
        Gauge.builder("ontograph.bolt.results.reserved", reserved, AtomicInteger::get)
                .description("已取得结果额度的 RUN，含执行、编码及等待拉取").register(registry);
        Gauge.builder("ontograph.bolt.results.buffered", buffered, AtomicInteger::get)
                .description("已完成编码且尚未关闭的结果对象数量").register(registry);
        Gauge.builder("ontograph.bolt.rows.buffered", rows, AtomicLong::get)
                .description("缓冲中尚未交给订阅回调的记录条数，不代表网络发送成功").register(registry);
        admitted = registry.counter("ontograph.bolt.connections.admitted");
        rejectedConnections = registry.counter("ontograph.bolt.connections.rejected");
        rejectedResults = registry.counter("ontograph.bolt.results.rejected");
    }

    void rejectConnection() {
        if (rejectedConnections != null) rejectedConnections.increment();
    }

    void rejectResult() {
        if (rejectedResults != null) rejectedResults.increment();
    }

    ConnectionLease connection() {
        return new ConnectionLease();
    }

    ResultLease reserve() {
        return new ResultLease();
    }

    final class ConnectionLease {
        private boolean authenticated, closed;

        ConnectionLease() {
            if (admitted != null) {
                admitted.increment();
                connections.incrementAndGet();
                unauthenticated.incrementAndGet();
            }
        }

        synchronized void authenticate() {
            if (closed || authenticated) return;
            authenticated = true;
            if (admitted != null) unauthenticated.decrementAndGet();
        }

        synchronized boolean close() {
            if (closed) return false;
            closed = true;
            if (admitted != null) {
                connections.decrementAndGet();
                if (!authenticated) unauthenticated.decrementAndGet();
            }
            return true;
        }
    }

    final class ResultLease {
        private boolean closed, active;
        private int remaining;

        ResultLease() {
            if (admitted != null) reserved.incrementAndGet();
        }

        synchronized void activate(int count) {
            if (closed || active) return;
            active = true;
            remaining = count;
            if (admitted != null) {
                buffered.incrementAndGet();
                rows.addAndGet(count);
            }
        }

        synchronized void consumed() {
            if (closed || !active || remaining == 0) return;
            remaining--;
            if (admitted != null) rows.decrementAndGet();
        }

        synchronized boolean close() {
            if (closed) return false;
            closed = true;
            if (admitted != null) {
                reserved.decrementAndGet();
                if (active) {
                    buffered.decrementAndGet();
                    rows.addAndGet(-remaining);
                }
            }
            return true;
        }
    }
}
