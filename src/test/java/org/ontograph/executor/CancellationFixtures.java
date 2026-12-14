package org.ontograph.executor;

import java.util.concurrent.ThreadFactory;

/**
 * 跨包测试通过同包夹具注入故障，不开放生产类的调度替身构造器。
 */
public final class CancellationFixtures {
    private CancellationFixtures() {
    }

    public static QueryCancellation withThreads(ThreadFactory threads) {
        return new QueryCancellation(threads);
    }
}
