package org.ontograph.service;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.analysis.AnalysisScope;
import org.ontograph.executor.analysis.LocalAnalysisLimits;
import org.ontograph.exploration.LocalGraphAnalysis;
import org.ontograph.planner.LocalGraphProcedures;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.frontier.MultiSourceReachability;
import org.ontograph.executor.frontier.WeightedShortestPath;
import org.ontograph.executor.frontier.WeightedShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.VertexBatches;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.exploration.ReachabilityExploration;
import org.ontograph.planner.ReachabilityProcedure;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.exploration.NeighborExpansion;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.observability.QueryObservation;
import org.ontograph.parser.CypherSyntax;
import org.ontograph.planner.Compiler;
import org.ontograph.planner.WeightedShortestPathProcedure;
import org.ontograph.service.GraphService.PublishedSchema;
import org.ontograph.service.GraphService.Result;

/**
 * 协议无关的Doris查询执行作用域，与映射发布、质量检查共用额度和连接池。
 * <p>统一顺序为：认领额度 → 编译 → 借连接 → 执行 → 结果归一化 → 归还连接 → 释放额度。
 * 所有SQL批次沿用同一取消上下文，HTTP与Bolt只负责协议状态，不各自复制这套资源管理。
 */
final class DorisQueryExecution {
    private static final Logger LOG = LoggerFactory.getLogger(DorisQueryExecution.class);
    private static final DateTimeFormatter UTC_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final DataSource dataSource;
    private final QueryAdmission querySlots;
    private final QueryMetrics metrics;
    private final TraversalLimits traversalLimits;
    private final ShortestPathLimits shortestLimits;
    private final ReachabilityLimits reachabilityLimits;
    private final WeightedShortestPathLimits weightedLimits;
    private final LocalAnalysisLimits analysisLimits;
    private final QueryResultLimits resultLimits;
    private final Query.ExecutionLimits executionLimits;
    private final VertexBatches vertexBatches = new VertexBatches();
    private final String instanceId;

    DorisQueryExecution(DataSource dataSource, Semaphore querySlots, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            String instanceId) {
        this(dataSource, new QueryAdmission(querySlots, QueryAdmissionLimits.IMMEDIATE), metrics,
                traversalLimits, shortestLimits, resultLimits, instanceId);
    }

    DorisQueryExecution(DataSource dataSource, QueryAdmission querySlots, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            String instanceId) {
        this(dataSource, querySlots, metrics, traversalLimits, shortestLimits, resultLimits, instanceId, ReachabilityLimits.DEFAULT);
    }

    DorisQueryExecution(DataSource dataSource, QueryAdmission querySlots, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            String instanceId, ReachabilityLimits reachabilityLimits) {
        this(dataSource, querySlots, metrics, traversalLimits, shortestLimits, resultLimits, instanceId,
                reachabilityLimits, WeightedShortestPathLimits.DEFAULT);
    }

    DorisQueryExecution(DataSource dataSource, QueryAdmission querySlots, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            String instanceId, ReachabilityLimits reachabilityLimits, WeightedShortestPathLimits weightedLimits) {
        this(dataSource, querySlots, metrics, traversalLimits, shortestLimits, resultLimits, instanceId,
                reachabilityLimits, weightedLimits, LocalAnalysisLimits.DEFAULT);
    }

    DorisQueryExecution(DataSource dataSource, QueryAdmission querySlots, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            String instanceId, ReachabilityLimits reachabilityLimits, WeightedShortestPathLimits weightedLimits,
            LocalAnalysisLimits analysisLimits) {
        this.analysisLimits = java.util.Objects.requireNonNull(analysisLimits);
        this.reachabilityLimits = java.util.Objects.requireNonNull(reachabilityLimits);
        this.weightedLimits = java.util.Objects.requireNonNull(weightedLimits);
        this.dataSource = dataSource;
        this.querySlots = querySlots;
        this.metrics = metrics;
        this.traversalLimits = traversalLimits;
        this.shortestLimits = shortestLimits;
        this.resultLimits = java.util.Objects.requireNonNull(resultLimits, "结果行数配置不能为空");
        this.executionLimits = resultLimits.executionLimits();
        this.instanceId = instanceId;
    }

    Query.ExecutionLimits executionLimits() {
        return executionLimits;
    }

    Query.ResultBudget resultBudget() {
        return new Query.ResultBudget(executionLimits);
    }

    @FunctionalInterface interface MappingCheck {
        void validate(java.sql.Connection db) throws SQLException;
    }

    @FunctionalInterface interface ExplorationRead {
        NeighborExpansion.Rows read(Map<String, Map<String, String>> columns, GraphElements.Runner runner) throws SQLException;
    }

    /** 定位、邻居元数据、分页扫描和属性回填共用额度、连接、期限、取消和观测。 */
    NeighborExpansion.Page explore(PublishedSchema published, Schema selected, String operation,
            QueryCancellation cancellation, ExplorationRead read) throws SQLException {
        return explore(published, selected, operation, cancellation, 5000, QueryObservation.Mode.SQL, read);
    }

    NeighborExpansion.Page explore(PublishedSchema published, Schema selected, String operation,
            QueryCancellation cancellation, int timeoutMs, QueryObservation.Mode mode, ExplorationRead read) throws SQLException {
        java.util.Objects.requireNonNull(cancellation, "取消上下文不能为空");
        var observation = metrics.observe(published.version(), operation);
        var outcome = QueryMetrics.Outcome.ERROR;
        Result result = null;
        try (var attached = cancellation.observe(observation)) {
            cancellation.check(); observation.exploration(mode);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            querySlots.acquire(cancellation);
            NeighborExpansion.Rows raw;
            try {
                java.sql.Connection db;
                try (var phase = observation.phase(QueryObservation.Stage.ACQUIRE)) {
                    db = dataSource.getConnection(); phase.success();
                }
                try (var owned = new ObservedConnection(db, observation, cancellation)) {
                    // 探索的元数据、分页和属性回填共享总截止时间，不能让每个批次重新获得完整预算。
                    try (var phase = observation.phase(QueryObservation.Stage.EXECUTE)) {
                        var columns = new java.util.HashMap<String, Map<String, String>>();
                        long metadataDeadline = Math.min(deadline, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5));
                        MappingStore.validateColumns(selected, db, columns, metadataDeadline, cancellation);
                        raw = read.read(columns, plan -> {
                            long remaining = deadline - System.nanoTime();
                            if (remaining <= 0) throw new Query.ExecutionTimeout("图探索预算已耗尽", timeoutMs);
                            int seconds = (int) Math.max(1, Math.min(60, (remaining + 999999999) / 1000000000));
                            var rows = Query.execute(db, plan, Math.min(seconds, executionLimits.timeoutSeconds()),
                                    cancellation, executionLimits);
                            if (deadline - System.nanoTime() <= 0) throw new Query.ExecutionTimeout("图探索预算已耗尽", timeoutMs);
                            return rows;
                        }); phase.success();
                    }
                    try (var phase = observation.phase(QueryObservation.Stage.NORMALIZE)) {
                        var budget = resultBudget();
                        var rows = raw.rows().stream().map(row -> {
                            var normalized = row.stream().map(value -> jsonValue(value, ElementLookup.scope(published.graph()))).toList();
                            budget.addRow(normalized); return normalized;
                        }).toList();
                        cancellation.check();
                        if (deadline - System.nanoTime() <= 0) throw new Query.ExecutionTimeout("图探索预算已耗尽", timeoutMs);
                        result = new Result(published.version(), raw.columns(), rows, false); phase.success();
                    }
                }
            } finally { querySlots.release(); }
            outcome = QueryMetrics.Outcome.SUCCESS;
            return new NeighborExpansion.Page(result, raw.nextCursor(), raw.edges(), raw.neighbors(), instanceId);
        } catch (SQLException | RuntimeException error) {
            outcome = QueryMetrics.outcome(error, cancellation.isCancelled());
            observation.failed(error, outcome);
            logSqlFailure(error, observation, outcome);
            throw error;
        } finally { metrics.finish(observation, outcome, result, operation); cancellation.completeSummary(observation, outcome, result); }
    }

    /** 每次请求独立记录结果与阶段；失败也结束观测，防止指标把异常路径遗留为活跃查询。 */
    Result query(PublishedSchema published, String cypher, Map<String, Object> parameters,
                 QueryCancellation cancellation, MappingCheck check) throws SQLException {
        java.util.Objects.requireNonNull(cancellation, "取消上下文不能为空");
        var observation = metrics.observe(published == null ? 0 : published.version(), cypher);
        var outcome = QueryMetrics.Outcome.ERROR;
        Result result = null;
        try (var attached = cancellation.observe(observation)) {
            result = execute(published, cypher, parameters, cancellation, observation, check);
            outcome = QueryMetrics.Outcome.SUCCESS;
            return result;
        } catch (SQLException | RuntimeException error) {
            outcome = QueryMetrics.outcome(error, cancellation.isCancelled());
            observation.failed(error, outcome);
            logSqlFailure(error, observation, outcome);
            throw error;
        } finally {
            // 覆盖编译、借连接、执行与组装；协议解码或映射读取之前的拒绝由 HTTP/Bolt 层观测。
            metrics.finish(observation, outcome, result, cypher);
            cancellation.completeSummary(observation, outcome, result);
        }
    }

    /** 关联快速502及超时的驱动分类；不输出异常原文、异常栈、SQL、参数或连接地址。 */
    private static void logSqlFailure(Throwable error, QueryObservation observation, QueryMetrics.Outcome outcome) {
        if (!(error instanceof SQLException sql) || outcome == QueryMetrics.Outcome.CANCELLED) return;
        String state = sql.getSQLState();
        // SQLState应为五位字母数字；不让非标准驱动把任意消息写入这个诊断字段。
        if (state == null || !state.matches("[A-Za-z0-9]{5}")) state = "unknown";
        LOG.warn("Doris查询失败 requestId={} outcome={} sqlState={} vendorCode={} type={}",
                observation.requestId(), outcome, state, sql.getErrorCode(), sql.getClass().getName());
    }

    private Result execute(PublishedSchema published, String cypher, Map<String, Object> parameters,
                           QueryCancellation cancellation, QueryObservation observation, MappingCheck check) throws SQLException {
        cancellation.check();
        var arguments = parameters == null ? Map.<String, Object>of() : parameters;
        CypherSyntax.validateText(cypher);
        // 先执行有界准入，再分配解析树与计划；额度贯穿编译、连接、执行及归一化。
        boolean admitted = false;
        try {
            if (querySlots.waits()) {
                try (var phase = observation.phase(QueryObservation.Stage.ACQUIRE)) {
                    querySlots.acquire(cancellation); admitted = true; phase.success();
                }
            } else {
                querySlots.acquire(cancellation); admitted = true;
            }
            long started = System.nanoTime();
            long deadline = started + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(reachabilityLimits.timeoutMs());
            var analysisScope = new AnalysisScope(cancellation, System.nanoTime()
                    + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(analysisLimits.timeoutMs()), analysisLimits);
            PreparedQuery prepared;
            try (var phase = observation.phase(QueryObservation.Stage.COMPILE)) {
                // 多取一行判断是否超过服务上限，调用方显式设置的较小LIMIT仍会生效。
                var call = CypherSyntax.procedure(cypher);
                if (call == null) {
                    var compiled = Compiler.compile(published.schema(), cypher, arguments, resultLimits.probeRows(),
                            traversalLimits, shortestLimits, resultLimits.maxListValues());
                    observation.mode(compiled.execution());
                    prepared = db -> executeCompiled(published, compiled, db, cancellation, observation, check);
                } else if (LocalGraphProcedures.kind(call) != null) {
                    var options = LocalGraphProcedures.parse(call, arguments, executionLimits);
                    observation.localAnalysis(options.kind() == LocalGraphProcedures.Kind.JACCARD);
                    if (options.mappingVersion() != published.version())
                        throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "局部分析请求的映射版本与发布版本不一致");
                    analysisScope.count("RESULT_ROWS", resultLimits.maxResultRows(),
                            options.kind() == LocalGraphProcedures.Kind.JACCARD ? options.pairs().size() : 1);
                    var analysis = LocalGraphAnalysis.prepare(published.graph(), published.schema(), options, analysisScope);
                    prepared = db -> localAnalysis(published, analysis, db, analysisScope, observation, check);
                } else if (WeightedShortestPathProcedure.matches(call)) {
                    observation.weightedPath();
                    var weighted = WeightedShortestPathProcedure.parse(call, arguments, resultLimits.maxListValues(), executionLimits);
                    if (weighted.mappingVersion() != published.version())
                        throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "加权最短路径请求的映射版本与本次发布版本不一致");
                    prepared = db -> weighted(published, weighted, db, cancellation, observation, check, started);
                } else {
                    observation.reachability();
                    var options = ReachabilityProcedure.parse(call, arguments, reachabilityLimits,
                            resultLimits.maxListValues(), executionLimits);
                    if (options.mappingVersion() != published.version())
                        throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "影响范围请求的映射版本与本次发布版本不一致");
                    var reachability = ReachabilityExploration.prepare(published.graph(), published.schema(), options);
                    MultiSourceReachability.check(cancellation, deadline, reachabilityLimits);
                    prepared = db -> reachability(published, reachability, db, deadline, cancellation, observation, check);
                }
                phase.success();
            }
            cancellation.check();
            java.sql.Connection connection;
            try (var phase = observation.phase(QueryObservation.Stage.ACQUIRE)) {
                long borrowing = System.nanoTime();
                connection = dataSource.getConnection();
                observation.borrowed(borrowing);
                phase.success();
            }
            try (var owned = new ObservedConnection(connection, observation, cancellation)) {
                cancellation.check();
                return prepared.run(owned.value());
            }
        } finally {
            if (admitted) querySlots.release();
        }
    }

    /** 准入后只准备一种查询，借到连接后在原取消、预算和观测上下文中执行。 */
    @FunctionalInterface
    private interface PreparedQuery {
        Result run(java.sql.Connection db) throws SQLException;
    }

    private Result executeCompiled(PublishedSchema published, Compiler.ReadQuery compiled, java.sql.Connection db,
            QueryCancellation cancellation, QueryObservation observation, MappingCheck check) throws SQLException {
        List<List<Object>> rows;
        try (var phase = observation.phase(QueryObservation.Stage.EXECUTE)) {
            if (check != null) check.validate(db);
            rows = vertexBatches.execute(db, published.graph(), published.version(), compiled,
                    cancellation, executionLimits, resultLimits.maxResultRows());
            phase.success();
        }
        try (var phase = observation.phase(QueryObservation.Stage.NORMALIZE)) {
            String scope = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(published.graph().getBytes(StandardCharsets.UTF_8)) + "/";
            var budget = resultBudget();
            // 按行转换并检查取消，避免为每个结果行反复创建流对象。
            int size = Math.min(rows.size(), resultLimits.maxResultRows());
            var result = new java.util.ArrayList<List<Object>>(size);
            for (int index = 0; index < size; index++) {
                cancellation.check();
                var row = rows.get(index);
                var normalized = new java.util.ArrayList<Object>(row.size());
                for (Object value : row) normalized.add(jsonValue(value, scope));
                budget.addRow(normalized);
                result.add(java.util.Collections.unmodifiableList(normalized));
            }
            cancellation.check();
            phase.success();
            return new Result(published.version(), compiled.columns(), List.copyOf(result),
                    rows.size() > resultLimits.maxResultRows());
        }
    }

    /** 局部分析沿用已借连接，所有SQL和CPU段共享总期限，最终结果必须完整。 */
    private Result localAnalysis(PublishedSchema published, LocalGraphAnalysis.Request request,
                                 java.sql.Connection db, AnalysisScope scope, QueryObservation observation,
                                 MappingCheck check) throws SQLException {
        List<List<Object>> rows;
        try (var phase = observation.phase(QueryObservation.Stage.EXECUTE)) {
            scope.check();
            if (check != null) check.validate(db);
            var columns = new java.util.HashMap<String, Map<String, String>>();
            MappingStore.validateColumns(request.schema(), db, columns, scope.deadline(), scope.cancellation());
            rows = LocalGraphAnalysis.read(request, columns, plan -> {
                scope.check();
                scope.count("FINAL_PARAMETERS", executionLimits.maxFinalParameters(), plan.parameters().size());
                long remaining = scope.deadline() - System.nanoTime();
                int seconds = (int) Math.max(1, (remaining + 999999999L) / 1000000000L);
                var values = Query.execute(db, plan, Math.min(seconds, executionLimits.timeoutSeconds()),
                        scope.cancellation(), executionLimits);
                scope.check(); return values;
            }, executionLimits, scope);
            phase.success();
        }
        try (var phase = observation.phase(QueryObservation.Stage.NORMALIZE)) {
            var budget = resultBudget();
            for (var row : rows) { scope.check(); budget.addRow(row); }
            scope.check();
            var columns = request.options().kind() == LocalGraphProcedures.Kind.JACCARD
                    ? LocalGraphProcedures.JACCARD_COLUMNS : LocalGraphProcedures.CYCLE_COLUMNS;
            var result = new Result(published.version(), columns, rows, false);
            phase.success(); return result;
        }
    }

    private Result weighted(PublishedSchema published, WeightedShortestPathProcedure.Options options,
                            java.sql.Connection db, QueryCancellation cancellation, QueryObservation observation,
                            MappingCheck check, long started) throws SQLException {
        long deadline = started + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(weightedLimits.timeoutMs());
        List<List<Object>> rows;
        try (var phase = observation.phase(QueryObservation.Stage.EXECUTE)) {
            if (check != null) check.validate(db);
            var bindings = WeightedShortestPathProcedure.bindings(published.graph(), published.schema(), options);
            rows = WeightedShortestPath.execute(published.graph(), bindings, options, db, cancellation,
                    executionLimits, weightedLimits, deadline);
            phase.success();
        }
        try (var phase = observation.phase(QueryObservation.Stage.NORMALIZE)) {
            // 点、边和路径中的端点一起补图作用域，允许原样用于画布选点和后续查询。
            String scope = ElementLookup.scope(published.graph());
            var row = rows.getFirst().stream().map(value -> jsonValue(value, scope)).toList();
            resultBudget().addRow(row);
            cancellation.check();
            if (deadline - System.nanoTime() <= 0)
                throw new Query.ExecutionTimeout("加权路径结果组装超时", weightedLimits.timeoutMs());
            phase.success();
            return new Result(published.version(), WeightedShortestPathProcedure.COLUMNS, List.of(row), false);
        }
    }

    /** 与普通查询共用已认领额度和连接；元数据、种子、邻接及整理均消耗同一个总期限。 */
    private Result reachability(PublishedSchema published, ReachabilityExploration.Request request,
                                java.sql.Connection db, long deadline, QueryCancellation cancellation,
                                QueryObservation observation, MappingCheck check) throws SQLException {
        List<List<Object>> rows;
        try (var phase = observation.phase(QueryObservation.Stage.EXECUTE)) {
            MultiSourceReachability.check(cancellation, deadline, reachabilityLimits);
            if (check != null) check.validate(db);
            long metadataDeadline = Math.min(deadline, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5));
            var columns = MappingStore.nativeColumns(request.schema(), db, metadataDeadline, cancellation);
            rows = ReachabilityExploration.read(request, columns, plan -> {
                MultiSourceReachability.check(cancellation, deadline, reachabilityLimits);
                long remaining = deadline - System.nanoTime();
                int seconds = (int) Math.max(1, (remaining + 999999999) / 1000000000);
                var values = Query.execute(db, plan, Math.min(seconds, executionLimits.timeoutSeconds()), cancellation, executionLimits);
                MultiSourceReachability.check(cancellation, deadline, reachabilityLimits);
                return values;
            }, cancellation, reachabilityLimits, resultLimits.maxResultRows(), executionLimits, deadline);
            phase.success();
        }
        try (var phase = observation.phase(QueryObservation.Stage.NORMALIZE)) {
            // 算法输出已是带图作用域的三列标量，完整结果不使用普通查询的前N行截断。
            MultiSourceReachability.check(cancellation, deadline, reachabilityLimits);
            var result = new Result(published.version(), ReachabilityProcedure.COLUMNS, rows, false);
            phase.success();
            return result;
        }
    }

    /** 独立记录连接归还阶段，关闭异常仍由 try-with-resources 保留原有抑制异常语义。 */
    private record ObservedConnection(java.sql.Connection value, QueryObservation observation,
                                      QueryCancellation cancellation) implements AutoCloseable {
        @Override public void close() throws SQLException {
            try (var phase = observation.phase(QueryObservation.Stage.RELEASE)) {
                try {
                    value.close();
                    phase.success();
                } catch (SQLException | RuntimeException error) {
                    cancellation.cleanupFailed();
                    throw error;
                }
            }
        }
    }

    /** 只在返回边界附加图作用域；点、边端点及路径中的身份必须一起转换，避免跨图误合并。 */
    private static Object jsonValue(Object value, String scope) {
        if (value instanceof GraphValue.Vertex vertex)
            return new GraphValue.Vertex(scope + vertex.elementId(), vertex.id(), vertex.labels(), jsonProperties(vertex.properties(), scope));
        if (value instanceof GraphValue.Edge edge)
            return new GraphValue.Edge(scope + edge.elementId(), edge.id(), edge.label(), scope + edge.source(), scope + edge.target(),
                    jsonProperties(edge.properties(), scope));
        if (value instanceof GraphValue.Path path)
            return new GraphValue.Path(path.vertices().stream().map(v -> (GraphValue.Vertex) jsonValue(v, scope)).toList(),
                    path.edges().stream().map(e -> (GraphValue.Edge) jsonValue(e, scope)).toList());
        if (value instanceof List<?> list) return list.stream().map(item -> jsonValue(item, scope)).toList();
        // Doris DATETIME 没有时区信息，HTTP 接口按约定将其解释为 UTC。
        if (value instanceof Timestamp timestamp) value = timestamp.toLocalDateTime();
        if (value instanceof LocalDateTime dateTime)
            return UTC_MILLIS.format(dateTime.toInstant(ZoneOffset.UTC));
        if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
        return value;
    }

    private static Map<String, Object> jsonProperties(Map<String, Object> values, String scope) {
        // 标量属性无需时间或嵌套图值转换，元素构造器仍会复制并冻结属性。
        boolean simple = true;
        for (Object value : values.values()) {
            if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) {
                simple = false;
                break;
            }
        }
        if (simple) return values;
        var properties = new java.util.LinkedHashMap<String, Object>();
        values.forEach((name, value) -> properties.put(name, jsonValue(value, scope)));
        return properties;
    }
}
