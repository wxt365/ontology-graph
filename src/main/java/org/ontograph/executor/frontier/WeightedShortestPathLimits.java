package org.ontograph.executor.frontier;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 3B请求内投影、队列和精确成本的有界预算。 */
@ConfigurationProperties("graph.weighted-shortest-path")
public record WeightedShortestPathLimits(@DefaultValue("100000") int maxVertices,
                                         @DefaultValue("200000") int maxEdges,
                                         @DefaultValue("200000") int maxQueueEntries,
                                         @DefaultValue("128") int maxCostDigits,
                                         @DefaultValue("10000") int timeoutMs) {
    public static final WeightedShortestPathLimits DEFAULT = new WeightedShortestPathLimits(100_000, 200_000, 200_000, 128, 10_000);
    public WeightedShortestPathLimits {
        if (maxVertices < 1 || maxVertices > 1_000_000 || maxEdges < 1 || maxEdges > 2_000_000
                || maxQueueEntries < 1 || maxQueueEntries > 2_000_000 || maxCostDigits < 1 || maxCostDigits > 512
                || timeoutMs < 1 || timeoutMs > 120_000)
            throw new IllegalArgumentException("graph.weighted-shortest-path预算不合法");
    }
}
