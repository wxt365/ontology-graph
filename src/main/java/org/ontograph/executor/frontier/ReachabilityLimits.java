package org.ontograph.executor.frontier;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 多起点影响范围的独立预算；邻接量按一层内全部关系、方向和批次累计。 */
@ConfigurationProperties(value = "graph.reachability", ignoreUnknownFields = false)
public record ReachabilityLimits(@DefaultValue("128") int maxSources,
                                 @DefaultValue("100000") int maxVisited,
                                 @DefaultValue("100000") int maxNeighbors,
                                 @DefaultValue("512") int batchSize,
                                 @DefaultValue("5000") int timeoutMs) {
    public static final ReachabilityLimits DEFAULT = new ReachabilityLimits(128, 100000, 100000, 512, 5000);

    public ReachabilityLimits {
        if (maxSources < 1 || maxSources > 1000 || maxVisited < 1 || maxVisited > 1000000
                || maxNeighbors < 1 || maxNeighbors > 1000000 || batchSize < 1 || batchSize > 512
                || timeoutMs < 100 || timeoutMs > 60000)
            throw new IllegalArgumentException("graph.reachability预算不合法：起点1..1000、访问/单层邻接1..1000000、"
                    + "批次1..512、超时100..60000毫秒");
    }
}
