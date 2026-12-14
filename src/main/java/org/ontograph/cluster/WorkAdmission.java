package org.ontograph.cluster;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.ontograph.metadata.storage.MetadataStorage;

/**
 * 新工作准入与在途工作分开；失去心跳期限后自行停止接单，不取消既有执行。
 */
@Component
@EnableConfigurationProperties(ClusterProperties.class)
public final class WorkAdmission {
    public enum State {STARTING, READY, DRAINING, UNAVAILABLE, STOPPING}

    private final boolean leased;
    private volatile State state;
    private volatile long leaseUntil;
    private volatile long wallLeaseUntil;

    public WorkAdmission(ClusterProperties properties) {
        this(properties, null);
    }

    @Autowired
    public WorkAdmission(ClusterProperties properties, @Nullable MetadataStorage storage) {
        // 已装配存储的正式实例都需新鲜的读取证据，FILE与共享库使用相同租约。
        leased = properties.enabled() || storage != null;
        state = leased ? State.STARTING : State.READY;
        leaseUntil = leased ? 0 : Long.MAX_VALUE;
        wallLeaseUntil = leased ? 0 : Long.MAX_VALUE;
    }

    private boolean leaseValid() {
        return !leased || System.nanoTime() - leaseUntil < 0 && System.currentTimeMillis() < wallLeaseUntil;
    }

    public boolean accepting() {
        return state == State.READY && leaseValid();
    }

    public boolean existingReachable() {
        return state != State.STOPPING && leaseValid();
    }

    public State state() {
        return state == State.READY && !accepting() ? State.UNAVAILABLE : state;
    }

    public void renew(State value, long leaseMs) {
        renewAt(value, leaseMs, System.nanoTime(), System.currentTimeMillis());
    }

    /**
     * 期限从发起续约前计时，不能把数据库提交/响应耗时额外加到本地租约上。
     */
    public synchronized void renewAt(State value, long leaseMs, long startedNanos, long startedMillis) {
        if (state == State.STOPPING) return;
        leaseUntil = startedNanos + leaseMs * 1000000;
        wallLeaseUntil = startedMillis + leaseMs;
        state = value;
    }

    /**
     * 单实例复查可恢复不可用状态，但不能撤销排空或关闭。
     */
    synchronized void readerVerifiedAt(long leaseMs, long startedNanos, long startedMillis) {
        renewAt(state == State.DRAINING ? State.DRAINING : State.READY, leaseMs, startedNanos, startedMillis);
    }

    public synchronized void drain() {
        if (state != State.STOPPING) state = State.DRAINING;
    }

    public synchronized void unavailable() {
        if (state != State.DRAINING && state != State.STOPPING) state = State.UNAVAILABLE;
    }

    public synchronized void stop() {
        state = State.STOPPING;
    }
}
