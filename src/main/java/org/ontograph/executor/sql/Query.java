package org.ontograph.executor.sql;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryObservation;
import org.ontograph.observability.QuerySummary;
import org.ontograph.planner.Compiler;

/**
 * 执行查询计划。HTTP 服务负责借用连接，命令行入口自行打开连接。
 */
public final class Query {
    /** 普通SQL的默认JDBC执行期限，单位秒；HTTP/Bolt通过graph.query.timeout-seconds覆盖。 */
    public static final int DEFAULT_TIMEOUT_SECONDS = 30;
    /** 单行结果估算字节数的默认保护值；HTTP/Bolt通过graph.query.max-row-bytes覆盖。 */
    public static final long MAX_ROW_BYTES = 512L * 1024;
    /** 累计结果估算字节数的默认保护值；HTTP/Bolt通过graph.query.max-result-bytes覆盖。 */
    public static final long MAX_RESULT_BYTES = 8L * 1024 * 1024;
    /** Frontier最终回填SQL的默认总绑定值数，包含候选键和原查询/量词参数。 */
    public static final int DEFAULT_MAX_FINAL_PARAMETERS = 32_768;
    /** Frontier候选及列表关系的默认SQL投影单元格数，包含空关系占位分支、NULL和字面量列。 */
    public static final long DEFAULT_MAX_FINAL_CELLS = 131_072;

    /** 一次执行显式传递的不可变预算，供SQL、遍历中间状态和最终组装共用。 */
    public record ExecutionLimits(int timeoutSeconds, long maxRowBytes, long maxResultBytes,
            int maxFinalParameters, long maxFinalCells) {
        public static final ExecutionLimits DEFAULT =
                new ExecutionLimits(DEFAULT_TIMEOUT_SECONDS, MAX_ROW_BYTES, MAX_RESULT_BYTES);

        public ExecutionLimits(int timeoutSeconds, long maxRowBytes, long maxResultBytes) {
            this(timeoutSeconds, maxRowBytes, maxResultBytes, DEFAULT_MAX_FINAL_PARAMETERS, DEFAULT_MAX_FINAL_CELLS);
        }

        public ExecutionLimits {
            if (maxFinalParameters < 1 || maxFinalParameters == Integer.MAX_VALUE
                    || maxFinalCells < 1 || maxFinalCells == Long.MAX_VALUE) {
                throw new IllegalArgumentException("graph.query.max-final-parameters必须在1..2147483646，"
                        + "max-final-cells必须在1..9223372036854775806；它们是组件预算，不是Doris固定限制");
            }
            if (timeoutSeconds < 1) {
                throw new IllegalArgumentException("graph.query.timeout-seconds 必须为正整数");
            }
            // 预留一个long位置，让饱和计数仍能明确表示超过上限，避免大配置导致加法溢出。
            if (maxRowBytes < 1 || maxResultBytes < 1 || maxResultBytes == Long.MAX_VALUE
                    || maxRowBytes > maxResultBytes) {
                throw new IllegalArgumentException(
                        "graph.query 字节预算必须满足 0 < max-row-bytes <= max-result-bytes < Long.MAX_VALUE");
            }
        }
    }

    /**
     * 大字段不能仅靠行数限制；超限时整条查询失败，避免返回不完整的成功结果。
     */
    public static final class ResultLimit extends RuntimeException {
        private final QuerySummary.Limit limit;

        public ResultLimit(String message) {
            this(message, null);
        }

        public ResultLimit(String message, QuerySummary.Limit limit) {
            super(message);
            this.limit = limit;
        }

        public QuerySummary.Limit limit() {
            return limit;
        }
    }

    public static final class Busy extends RuntimeException {
        public Busy() {
            super("并发查询已达到上限，请稍后重试");
        }
    }

    /**
     * 仅本地期限检查携带已知预算；源端超时不能推测为命中同一个本地限制。
     */
    public static final class ExecutionTimeout extends SQLTimeoutException {
        private final QuerySummary.Limit limit;

        public ExecutionTimeout(String message, long timeoutMs) {
            super(message);
            limit = new QuerySummary.Limit("EXECUTION_TIMEOUT_MS", timeoutMs, null);
        }

        public QuerySummary.Limit limit() {
            return limit;
        }
    }

    /**
     * 按标量的 JSON 表示估算负载，限制累积结果；不代表 JDBC 驱动的峰值内存上限。
     */
    public static final class ResultBudget {
        /** 整数计数每轮移除4个十进制位，避免逐个值创建临时字符串。 */
        private static final long DECIMAL_CHUNK = 10_000L;
        private final ExecutionLimits limits;
        private long bytes;

        /** 未装配Spring的工具及独立报告继续使用默认值，不修改共享静态变量。 */
        public ResultBudget() {
            this(ExecutionLimits.DEFAULT);
        }

        public ResultBudget(ExecutionLimits limits) {
            this.limits = Objects.requireNonNull(limits, "执行预算不能为空");
        }

        public void addRow(List<Object> row) {
            account(rowSize(row));
        }

        /** 同一候选同时计入本层和全局预算。两个计数器独立累计，只复用同口径的行估算。 */
        public void addRow(List<Object> row, ResultBudget cumulative) {
            if (!limits.equals(cumulative.limits)) throw new IllegalArgumentException("字节预算口径不一致");
            long size = rowSize(row);
            account(size);
            cumulative.account(size);
        }

        private long rowSize(List<Object> row) {
            long size = 2;
            for (Object value : row) {
                size = sum(size, sum(valueBytes(value, 0), 1));
                checkRow(size);
            }
            checkRow(size);
            return size;
        }

        private void account(long size) {
            bytes = sum(bytes, size);
            if (bytes > limits.maxResultBytes()) {
                throw exceeded("累计结果", "RESULT_BYTES", limits.maxResultBytes(), bytes);
            }
        }

        /** 路径回填前可用保守下界提前拒绝；完整组装后仍须addRow核对。 */
        public void checkRow(long estimatedBytes) {
            if (estimatedBytes > limits.maxRowBytes()) {
                throw exceeded("单行结果", "ROW_BYTES", limits.maxRowBytes(), estimatedBytes);
            }
        }

        private static ResultLimit exceeded(String title, String constraint, long maximum, long observed) {
            return new ResultLimit(title + "超过估算字节预算：限制=" + maximum + "字节，当前估算=" + observed
                    + "字节，请减少返回属性或缩小查询范围", new QuerySummary.Limit(constraint, maximum, observed));
        }

        private static long sum(long left, long right) {
            return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
        }

        private long valueBytes(Object value, int depth) {
            if (depth > 32)
                throw new ResultLimit("结果嵌套超过 32 层", new QuerySummary.Limit("RESULT_DEPTH", 32, (long) depth));
            if (value instanceof GraphKey.Tuple tuple) return valueBytes(tuple.values(), depth + 1);
            if (value instanceof GraphValue.Vertex vertex) {
                // 与四字段列表相同的字节口径，不为每行临时分配包装列表。
                long size = 64 + 2 + 4;
                size = sum(size, valueBytes(vertex.elementId(), depth + 2));
                size = sum(size, valueBytes(vertex.id(), depth + 2));
                size = sum(size, valueBytes(vertex.labels(), depth + 2));
                return sum(size, valueBytes(vertex.properties(), depth + 2));
            }
            if (value instanceof GraphValue.Edge edge)
                return sum(valueBytes(List.of(edge.elementId(), edge.id(), edge.label(), edge.source(), edge.target(),
                        edge.properties()), depth + 1), 64);
            if (value instanceof GraphValue.Path path)
                return sum(valueBytes(List.of(path.vertices(), path.edges()), depth + 1), 64);
            if (value instanceof Map<?, ?> map) {
                long size = 2;
                for (var entry : map.entrySet()) {
                    size = sum(size, sum(sum(valueBytes(entry.getKey(), depth + 1),
                            valueBytes(entry.getValue(), depth + 1)), 2));
                    if (size > limits.maxRowBytes()) break;
                }
                return size;
            }
            if (value instanceof List<?> list) {
                long size = 2;
                for (Object item : list) {
                    size = sum(size, sum(valueBytes(item, depth + 1), 1));
                    if (size > limits.maxRowBytes()) break;
                }
                return size;
            }
            if (value instanceof String text) {
                long size = 2;
                for (int i = 0; i < text.length(); i++) {
                    char ch = text.charAt(i);
                    if (ch < 0x20) size += 6;
                    else if (ch == '"' || ch == '\\') size += 2;
                    else if (ch < 0x80) size++;
                    else if (ch < 0x800) size += 2;
                    else if (Character.isHighSurrogate(ch) && i + 1 < text.length()
                            && Character.isLowSurrogate(text.charAt(i + 1))) {
                        size += 4;
                        i++;
                    } else size += 3;
                    if (size > limits.maxRowBytes()) break;
                }
                return size;
            }
            if (value instanceof byte[] binary) return 2 + ((binary.length + 2L) / 3) * 4;
            if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte)
                return integerBytes(((Number) value).longValue());
            if (value instanceof Number number) return number.toString().length();
            // 日期的最终字符串在 GraphService 中规范化，此处给出足够的预留量。
            return 64;
        }

        private static long integerBytes(long value) {
            // 在负数域计数，Long.MIN_VALUE也可直接处理，不对最小负数取绝对值。
            long remaining = value > 0 ? -value : value;
            long size = value < 0 ? 2 : 1; // 至少1位数字，负数另计符号。
            while (remaining <= -DECIMAL_CHUNK) {
                remaining /= DECIMAL_CHUNK;
                size += 4;
            }
            if (remaining <= -1_000) size += 3;
            else if (remaining <= -100) size += 2;
            else if (remaining <= -10) size++;
            return size;
        }
    }

    public static final class TraversalLimit extends RuntimeException {
        private final QuerySummary.Limit limit;

        public TraversalLimit(int maxVisited) {
            super("最短路径搜索超过 " + maxVisited + " 个顶点");
            limit = new QuerySummary.Limit("VISITED_VERTICES", maxVisited, null);
        }

        public TraversalLimit(String message) {
            this(message, null);
        }

        public TraversalLimit(String message, QuerySummary.Limit limit) {
            super(message);
            this.limit = limit;
        }

        public QuerySummary.Limit limit() {
            return limit;
        }
    }


    public static List<List<Object>> execute(Connection db, Compiler.Execution execution) throws SQLException {
        return execute(db, execution, new QueryCancellation());
    }

    public static List<List<Object>> execute(Connection db, Compiler.Execution execution, QueryCancellation cancellation) throws SQLException {
        return execute(db, execution, cancellation, ExecutionLimits.DEFAULT);
    }

    public static List<List<Object>> execute(Connection db, Compiler.Execution execution,
            QueryCancellation cancellation, ExecutionLimits limits) throws SQLException {
        cancellation.check();
        Objects.requireNonNull(limits, "执行预算不能为空");
        if (execution instanceof Compiler.TraversalExecution traversal) return traversal.execute(db, cancellation, limits);
        return execute(db, (Compiler.Plan) execution, limits.timeoutSeconds(), cancellation, limits);
    }

    public static List<List<Object>> execute(Connection db, Compiler.Plan plan) throws SQLException {
        return execute(db, plan, DEFAULT_TIMEOUT_SECONDS);
    }

    public static List<List<Object>> execute(Connection db, Compiler.Plan plan, int timeoutSeconds) throws SQLException {
        return execute(db, plan, timeoutSeconds, new QueryCancellation());
    }

    public static List<List<Object>> execute(Connection db, Compiler.Plan plan, int timeoutSeconds, QueryCancellation cancellation) throws SQLException {
        return execute(db, plan, timeoutSeconds, cancellation, ExecutionLimits.DEFAULT);
    }

    /** 显式期限用于遍历批次；字节预算沿用同一份实例配置。 */
    public static List<List<Object>> execute(Connection db, Compiler.Plan plan, int timeoutSeconds,
            QueryCancellation cancellation, ExecutionLimits limits) throws SQLException {
        return execute(db, plan, timeoutSeconds, cancellation, limits, null);
    }

    static List<List<Object>> execute(Connection db, Compiler.Plan plan, int timeoutSeconds,
            QueryCancellation cancellation, ExecutionLimits limits, VertexBatches.Transfer transfer) throws SQLException {
        cancellation.check();
        if (timeoutSeconds < 1) throw new IllegalArgumentException("SQL执行期限必须为正整数秒");
        Objects.requireNonNull(limits, "执行预算不能为空");
        try (var call = cancellation.statement()) {
            try {
                var rows = executeStatement(db, plan, timeoutSeconds, cancellation, call, limits, transfer);
                call.success();
                return rows;
            } catch (SQLException | RuntimeException error) {
                call.failed(error);
                throw error;
            }
        }
    }

    private static List<List<Object>> executeStatement(Connection db, Compiler.Plan plan, int timeoutSeconds,
            QueryCancellation cancellation, QueryObservation.StatementCall call, ExecutionLimits limits,
            VertexBatches.Transfer transfer) throws SQLException {
        // 这里只关闭语句和结果集，连接由调用方管理，使多阶段查询可以复用它。
        String sql = transfer == null ? plan.sql() : transfer.sql(plan.sql());
        var stmt = db.prepareStatement(call.diagnosticSql(sql, timeoutSeconds));
        try (var closedStatement = cancellation.closing(stmt)) {
            stmt.setQueryTimeout(timeoutSeconds);
            // Doris 使用 Connector/J 的逐行读取模式，避免先在驱动中缓存全部结果。
            stmt.setFetchSize(Integer.MIN_VALUE);
            for (int i = 0; i < plan.parameters().size(); i++) {
                Object value = plan.parameters().get(i);
                // Connector/J直接setObject绑定BigInteger的128位边界等值查询实测未命中；
                // Doris LARGEINT 使用精确十进制数值绑定，列比较仍由原生数值类型执行。
                if (value instanceof java.math.BigInteger integer)
                    stmt.setBigDecimal(i + 1, new java.math.BigDecimal(integer));
                else stmt.setObject(i + 1, value);
            }
            try (var registration = cancellation.register(stmt)) {
                cancellation.check();
                call.executing();
                var result = stmt.executeQuery();
                try (var closedResult = cancellation.closing(result)) {
                    var rows = new ArrayList<List<Object>>();
                    var budget = new ResultBudget(limits);
                    var assembledBudget = new ResultBudget(limits);
                    var metadata = result.getMetaData();
                    int width = metadata.getColumnCount();
                    if (transfer != null) transfer.inspect(metadata);
                    boolean packed = transfer != null && transfer.packed;
                    int logicalWidth = packed ? (width - 1) / VertexBatches.ROWS : width;
                    // 只对驱动明确返回 Long 的有符号 BIGINT 走原生读取。LARGEINT、无符号数等保留驱动类型。
                    var longs = new boolean[width];
                    for (int i = 1; i <= width; i++) {
                        longs[i - 1] = metadata.getColumnType(i) == Types.BIGINT && metadata.isSigned(i)
                                && Long.class.getName().equals(metadata.getColumnClassName(i));
                    }
                    // 单键和标量投影仍经 read 校验类型和列宽，组装前后值完全相同，只计一次预算。
                    boolean unchanged = plan.shape().columns().stream().allMatch(column ->
                            column instanceof ResultShape.Scalar || column instanceof ResultShape.Key key && key.width() == 1);
                    boolean flat = plan.shape().columns().isEmpty();
                    var row = new ArrayList<Object>(logicalWidth);
                    boolean available = result.next();
                    call.firstResponse();
                    while (available) {
                        // 指标按物理 JDBC 行计数。每个逻辑行仍执行取消、字节预算和原始类型校验。
                        int count = packed ? transfer.count(result) : 1;
                        for (int slot = 0; slot < count; slot++) {
                            cancellation.check();
                            if (flat) row = new ArrayList<>(logicalWidth);
                            else row.clear();
                            int offset = packed ? 2 + slot * logicalWidth : 1;
                            for (int i = offset; i < offset + logicalWidth; i++) {
                                if (longs[i - 1]) {
                                    long value = result.getLong(i);
                                    row.add(result.wasNull() ? null : value);
                                } else row.add(result.getObject(i));
                            }
                            if (slot == 0) call.row();
                            budget.addRow(row);
                            var assembled = plan.shape().read(row);
                            if (!unchanged) assembledBudget.addRow(assembled);
                            rows.add(assembled);
                        }
                        available = result.next();
                    }
                    call.drained();
                    cancellation.check();
                    return rows;
                }
            }
        } catch (SQLException error) {
            // 驱动对 KILL QUERY 的异常类型不完全一致，对外统一请求取消语义并保留原始错误。
            if (cancellation.isCancelled() && !(error instanceof QueryCancellation.Cancelled)) {
                var cancelled = cancellation.cancelledError();
                cancelled.addSuppressed(error);
                throw cancelled;
            }
            throw error;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("用法：Query 映射文件 'Cypher 查询'");
        var query = Compiler.compile(Schema.load(Path.of(args[0])), args[1], Map.of(), Compiler.MAX_ROWS);
        String url = Objects.requireNonNull(System.getenv("GRAPH_JDBC_URL"), "请设置 GRAPH_JDBC_URL");
        try (var db = DriverManager.getConnection(url, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"))) {
            System.out.println(new ObjectMapper().writeValueAsString(execute(db, query.execution())));
        }
    }
}
