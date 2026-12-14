package org.ontograph.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import org.ontograph.executor.sql.Query;
import org.ontograph.planner.Compiler;

/**
 * HTTP/Bolt共用的结果行数、估算字节数、普通SQL期限、IN列表及Frontier回填预算，修改配置后重启生效。
 * <p>字节预算不等同于JDBC/堆内存峰值；遍历仍受各自总期限和数量预算约束。
 */
@ConfigurationProperties(value = "graph.query", ignoreUnknownFields = false)
public record QueryResultLimits(
        @DefaultValue("" + Compiler.MAX_ROWS) int maxResultRows,
        @DefaultValue("" + Query.MAX_ROW_BYTES) DataSize maxRowBytes,
        @DefaultValue("" + Query.MAX_RESULT_BYTES) DataSize maxResultBytes,
        @DefaultValue("" + Query.DEFAULT_TIMEOUT_SECONDS) int timeoutSeconds,
        @DefaultValue("" + Compiler.DEFAULT_MAX_LIST_VALUES) int maxListValues,
        @DefaultValue("" + Query.DEFAULT_MAX_FINAL_PARAMETERS) int maxFinalParameters,
        @DefaultValue("" + Query.DEFAULT_MAX_FINAL_CELLS) long maxFinalCells) {
    public static final QueryResultLimits DEFAULT = new QueryResultLimits(Compiler.MAX_ROWS,
            DataSize.ofBytes(Query.MAX_ROW_BYTES), DataSize.ofBytes(Query.MAX_RESULT_BYTES),
            Query.DEFAULT_TIMEOUT_SECONDS, Compiler.DEFAULT_MAX_LIST_VALUES);

    public QueryResultLimits(int maxResultRows, DataSize maxRowBytes, DataSize maxResultBytes,
            int timeoutSeconds, int maxListValues) {
        this(maxResultRows, maxRowBytes, maxResultBytes, timeoutSeconds, maxListValues,
                Query.DEFAULT_MAX_FINAL_PARAMETERS, Query.DEFAULT_MAX_FINAL_CELLS);
    }

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public QueryResultLimits {
        // 服务多取一行检测截断，必须保留int范围内的一个位置，拒绝零、负数及溢出配置。
        if (maxResultRows < 1 || maxResultRows == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("graph.query.max-result-rows 必须在1到2147483646之间");
        }
        if (maxRowBytes == null || maxResultBytes == null) {
            throw new IllegalArgumentException("graph.query.max-row-bytes和max-result-bytes不能为空");
        }
        new Query.ExecutionLimits(timeoutSeconds, maxRowBytes.toBytes(), maxResultBytes.toBytes(),
                maxFinalParameters, maxFinalCells);
        Compiler.validateMaxListValues(maxListValues);
    }

    /** 实际编译上限包含一行探测数据；该行只用于判断截断，不返回给调用方。 */
    public int probeRows() {
        return maxResultRows + 1;
    }

    /** 只创建不可变预算；各SQL/遍历阶段分别计数，不共享可变结果缓冲。 */
    public Query.ExecutionLimits executionLimits() {
        return new Query.ExecutionLimits(timeoutSeconds, maxRowBytes.toBytes(), maxResultBytes.toBytes(),
                maxFinalParameters, maxFinalCells);
    }
}
