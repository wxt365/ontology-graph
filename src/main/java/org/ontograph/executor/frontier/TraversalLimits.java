package org.ontograph.executor.frontier;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Frontier 的请求预算；命中路径上限同时约束最终提交 Doris 的参数关系规模。
 */
@ConfigurationProperties("graph.traversal")
public record TraversalLimits(
        @DefaultValue("16") int maxHops,
        @DefaultValue("1000") int maxSeeds,
        @DefaultValue("5000") int maxFrontier,
        @DefaultValue("20000") int maxStates,
        @DefaultValue("1000") int maxMatches,
        @DefaultValue("128") int batchSize,
        @DefaultValue("5000") int timeoutMs) {
    public static final TraversalLimits DEFAULT = new TraversalLimits(16, 1000, 5000, 20000, 1000, 128, 5000);

    public TraversalLimits {
        if (maxHops < 0 || maxHops > 32 || maxSeeds < 1 || maxSeeds > 10000
                || maxFrontier < 1 || maxFrontier > 100000 || maxStates < 1 || maxStates > 1000000
                || maxMatches < 1 || maxMatches > 1000 || batchSize < 1 || batchSize > 512
                || timeoutMs < 100 || timeoutMs > 60000)
            throw new IllegalArgumentException("graph.traversal 预算不合法：跳数 0..32、起点 1..10000、前沿 1..100000、"
                    + "状态 1..1000000、命中路径 1..1000、批次 1..512、超时 100..60000 毫秒");
    }
}
