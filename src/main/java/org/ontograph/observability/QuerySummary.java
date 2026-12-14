package org.ontograph.observability;

import java.util.List;
import java.util.Map;

/**
 * 单次执行的有界诊断；不保存语句、参数、元素身份、业务结果或数据库异常原文。
 */
public record QuerySummary(long schemaVersion, String mode, String reason, String outcome,
                           String stage, long elapsedMs, Map<String, Long> stageMs, Long backfillMs,
                           long sqlAttempts, long sqlExecutions, long jdbcRows, Map<String, Long> work,
                           List<Layer> layers, long omittedLayers, Failure failure, Long returnedRows,
                           Boolean resultTruncated,
                           Long dorisScannedRows, int profiledStatements, String profileStatus) {
    public QuerySummary {
        stageMs = Map.copyOf(stageMs);
        work = Map.copyOf(work);
        layers = List.copyOf(layers);
    }

    /**
     * segment从0开始，depth从1开始；BFS按顶点去重，普通遍历仍保留不同路径状态。
     */
    public record Layer(long sequence, int segment, int depth, long inputVertices, String recordKind,
                        long adjacencyBatches, long adjacencyRecords, boolean completed, boolean targetFound) {
    }

    public record Failure(String code, String stage, Long layer, Limit limit) {
    }

    /**
     * 仅由内部预算检查提供结构化限制，不从异常文本解析或复制源端错误。
     */
    public record Limit(String constraint, long maximum, Long observed) {
    }
}
