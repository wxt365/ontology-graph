package org.ontograph.executor.frontier;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 最短路径的查询级预算；逐层邻接计数含跨类型、方向及批次的重复读取。
 */
@ConfigurationProperties("graph.shortest")
public record ShortestPathLimits(@DefaultValue("100000") int maxVisited,
                                 @DefaultValue("100000") int maxNeighbors,
                                 @DefaultValue("512") int batchSize,
                                 @DefaultValue("5000") int timeoutMs) {
    public static final ShortestPathLimits DEFAULT = new ShortestPathLimits(100000, 100000, 512, 5000);

    public ShortestPathLimits {
        if (maxVisited < 1 || maxVisited > 1000000 || maxNeighbors < 1 || maxNeighbors > 1000000
                || batchSize < 1 || batchSize > 512 || timeoutMs < 100 || timeoutMs > 60000)
            throw new IllegalArgumentException("graph.shortest 预算不合法：访问顶点/单层邻接 1..1000000、批次 1..512、超时 100..60000 毫秒");
    }
}
