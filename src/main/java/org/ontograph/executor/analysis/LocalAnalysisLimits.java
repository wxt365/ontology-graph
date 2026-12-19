package org.ontograph.executor.analysis;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 交互式局部分析额度；超限整条失败，不把截断的子图报告为完整结论。 */
@ConfigurationProperties(value = "graph.local-analysis", ignoreUnknownFields = false)
public record LocalAnalysisLimits(@DefaultValue("128") int maxPairs,
                                  @DefaultValue("512") int maxVertices,
                                  @DefaultValue("10000") int maxNeighbors,
                                  @DefaultValue("20000") int maxEdges,
                                  @DefaultValue("10000") int timeoutMs) {
    public static final LocalAnalysisLimits DEFAULT = new LocalAnalysisLimits(128, 512, 10000, 20000, 10000);

    public LocalAnalysisLimits {
        if (maxPairs < 1 || maxPairs > 512 || maxVertices < 1 || maxVertices > 1024
                || maxNeighbors < 1 || maxNeighbors > 1000000 || maxEdges < 1 || maxEdges > 1000000
                || timeoutMs < 100 || timeoutMs > 120000) {
            throw new IllegalArgumentException("graph.local-analysis预算不合法：节点对1..512、顶点1..1024、"
                    + "邻居/边1..1000000、期限100..120000毫秒");
        }
    }
}
