package org.ontograph.api.execution;

import java.util.function.LongSupplier;

/**
 * 诊断测试复用可控时钟，生产账本的时钟替身构造器仍保留在包内。
 */
public final class ExecutionFixtures {
    private ExecutionFixtures() {
    }

    public static HttpExecutions withClock(int maximum, long reservationMs, long retentionMs, LongSupplier clock) {
        return new HttpExecutions(maximum, reservationMs, retentionMs, clock);
    }
}
