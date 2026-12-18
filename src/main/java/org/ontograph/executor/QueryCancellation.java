package org.ontograph.executor;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.ontograph.observability.QueryMetrics;
import org.ontograph.observability.QueryObservation;
import org.ontograph.observability.QuerySummary;
import org.ontograph.service.GraphService;

/**
 * 请求级取消信号，贯穿单 SQL 和分批遍历。网络线程只置位，不在 event loop 内执行 JDBC cancel。
 * Statement 离开作用域前等待取消任务结束，避免迟到的取消误伤已归池连接上的下一条查询。
 */
public final class QueryCancellation {
    private static final Logger LOG = LoggerFactory.getLogger(QueryCancellation.class);
    private static final ThreadFactory CANCELLATION_THREADS = Thread.ofVirtual().name("ontograph-jdbc-cancel").factory();
    private final ThreadFactory cancellationThreads;
    private volatile boolean cancelled;
    private volatile SQLException cancellationFailure;
    private volatile boolean cleanupFailed;
    private Registration active;
    private volatile QueryObservation observation = QueryObservation.NONE;
    private volatile boolean diagnostics;
    private volatile QuerySummary completedSummary;
    private volatile long diagnosticsStarted;
    private final java.util.concurrent.atomic.AtomicLong diagnosticAttempts = new java.util.concurrent.atomic.AtomicLong(),
            diagnosticExecutions = new java.util.concurrent.atomic.AtomicLong(), diagnosticRows = new java.util.concurrent.atomic.AtomicLong();

    public static final class Cancelled extends SQLException {
        public Cancelled() {
            super("查询已取消", "57014");
        }
    }

    public QueryCancellation() {
        this(CANCELLATION_THREADS);
    }

    QueryCancellation(ThreadFactory cancellationThreads) {
        this.cancellationThreads = Objects.requireNonNull(cancellationThreads);
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /**
     * 供HTTP状态接口区分本地执行已结束与JDBC取消失败；不暴露数据库错误原文。
     */
    public boolean cancellationFailed() {
        return cancellationFailure != null || cleanupFailed;
    }

    public void cleanupFailed() {
        cleanupFailed = true;
    }

    /**
     * 资源关闭异常不得被“已取消”掩盖；作用域退出不等于关闭成功。
     */
    public AutoCloseableSql closing(AutoCloseable resource) {
        return closing(this, resource);
    }

    public static AutoCloseableSql closing(QueryCancellation cancellation, AutoCloseable resource) {
        return () -> {
            try {
                resource.close();
            } catch (SQLException error) {
                if (cancellation != null) cancellation.cleanupFailed();
                throw error;
            } catch (RuntimeException | Error error) {
                if (cancellation != null) cancellation.cleanupFailed();
                throw error;
            } catch (Exception error) {
                if (cancellation != null) cancellation.cleanupFailed();
                throw new SQLException("关闭查询资源失败", error);
            }
        };
    }

    @FunctionalInterface
    public interface AutoCloseableSql extends AutoCloseable {
        @Override
        void close() throws SQLException;
    }

    public QueryObservation observation() {
        return observation;
    }

    public void enableDiagnostics() {
        diagnosticsStarted = System.nanoTime();
        diagnostics = true;
    }

    public long preparationNanos() {
        return Math.max(0, System.nanoTime() - diagnosticsStarted);
    }

    public long preparationNanos(long until) {
        return Math.max(0, until - diagnosticsStarted);
    }

    public boolean diagnosticsEnabled() {
        return diagnostics;
    }

    public void diagnosticAttempt() {
        if (diagnostics) diagnosticAttempts.incrementAndGet();
    }

    public void diagnosticExecuting() {
        if (diagnostics) diagnosticExecutions.incrementAndGet();
    }

    public void diagnosticRow() {
        if (diagnostics) diagnosticRows.incrementAndGet();
    }

    public long diagnosticAttempts() {
        return diagnosticAttempts.get();
    }

    public long diagnosticExecutions() {
        return diagnosticExecutions.get();
    }

    public long diagnosticRows() {
        return diagnosticRows.get();
    }

    public QueryObservation.StatementCall statement() {
        return observation.statement(this);
    }

    /**
     * 在途返回当前观测，结束后回读冻结摘要；尚未进入编译时只返回准备阶段，不能伪造SQL执行信息。
     */
    public QuerySummary summary() {
        var current = observation;
        if (current != QueryObservation.NONE) return current.summary(null, null);
        var completed = completedSummary;
        return completed != null || !diagnostics ? completed : preliminarySummary("running", null);
    }

    private QuerySummary preliminarySummary(String outcome, String code) {
        long elapsed = TimeUnit.NANOSECONDS.toMillis(preparationNanos());
        return new QuerySummary(0, "unknown", "NOT_SELECTED", outcome, "preparation", elapsed,
                java.util.Map.of("preparation", elapsed), null, diagnosticAttempts(), diagnosticExecutions(), diagnosticRows(),
                java.util.Map.of(), java.util.List.of(), 0, code == null ? null : new QuerySummary.Failure(code, "preparation", null, null),
                null, null, null, 0, "NOT_COLLECTED", java.util.List.of(), 0, null);
    }

    public void finishDiagnostics(String outcome, String code) {
        if (diagnostics && completedSummary == null) completedSummary = preliminarySummary(outcome, code);
    }

    public void completeSummary(QueryObservation value, QueryMetrics.Outcome outcome, GraphService.Result result) {
        if (diagnostics) completedSummary = value.summary(outcome, result);
    }

    /**
     * 一个上下文同一时间只属于一个请求；结束后移除引用，Bolt 拉取不冒充服务执行时间。
     */
    public synchronized ObservationRegistration observe(QueryObservation value) {
        if (observation != QueryObservation.NONE || active != null)
            throw new IllegalStateException("取消上下文正在被其他查询使用");
        if (diagnostics) {
            value.enableDetails(this);
            completedSummary = null;
        }
        observation = value;
        return new ObservationRegistration(value);
    }

    public final class ObservationRegistration implements AutoCloseable {
        private final QueryObservation value;

        public ObservationRegistration(QueryObservation value) {
            this.value = value;
        }

        @Override
        public void close() {
            synchronized (QueryCancellation.this) {
                if (observation == value) observation = QueryObservation.NONE;
            }
        }
    }

    public void check() throws Cancelled {
        if (cancelled) throw cancelledError();
    }

    public Cancelled cancelledError() {
        var error = new Cancelled();
        if (cancellationFailure != null) error.addSuppressed(cancellationFailure);
        return error;
    }

    /**
     * 取消标记单向置位；即使尚未注册Statement，后续检查也会阻止查询继续执行。
     */
    public synchronized void cancel() {
        if (!cancelled) observation.cancellationRequested();
        cancelled = true;
        if (active != null) active.startCancellation();
    }

    /**
     * 注册当前SQL并在开始前再次检查取消；遍历批次串行复用上下文，禁止并行覆盖活跃Statement。
     */
    public synchronized Registration register(Statement statement) throws SQLException {
        check();
        if (active != null) throw new IllegalStateException("同一取消上下文不能并发执行多条 SQL");
        // Connector/J多FE代理的execute和cancel共用连接锁。必须在执行前解包物理语句，
        // 否则取消线程只能等原查询结束。用具体类穿过Hikari与驱动两层代理；仅取消使用它，
        // 执行、故障切换和资源关闭仍由原包装语句负责；退出注册仍等待取消结束，防止误伤连接复用。
        if (statement.isWrapperFor(com.mysql.cj.jdbc.StatementImpl.class)) {
            statement = statement.unwrap(com.mysql.cj.jdbc.StatementImpl.class);
        }
        return active = new Registration(statement);
    }

    public final class Registration implements AutoCloseable {
        private final Statement statement;
        private final CountDownLatch finished = new CountDownLatch(1);
        private CompletableFuture<Void> cancellation;

        private Registration(Statement statement) {
            this.statement = statement;
        }

        // 调用方持有 QueryCancellation 的锁，保证每条活跃语句只创建一个取消任务。
        private void startCancellation() {
            if (cancellation != null) return;
            cancellation = new CompletableFuture<>();
            var observation = QueryCancellation.this.observation;
            var call = observation.cancellation();
            try {
                var thread = cancellationThreads.newThread(() -> {
                    try {
                        // Connector/J 在 execute 开始前调用 cancel 可能无效；短周期重试覆盖注册到执行的竞争窗口。
                        while (finished.getCount() != 0) {
                            try {
                                call.attempt();
                                statement.cancel();
                            } catch (SQLException error) {
                                call.failed();
                                cancellationFailure = error;
                                LOG.warn("Doris 取消请求失败 requestId={} SQLState={} code={}", observation.requestId(), error.getSQLState(), error.getErrorCode());
                                break;
                            }
                            if (finished.await(50, TimeUnit.MILLISECONDS)) break;
                        }
                    } catch (InterruptedException error) {
                        call.failed();
                        Thread.currentThread().interrupt();
                    } catch (RuntimeException error) {
                        call.failed();
                        cancellationFailure = new SQLException("JDBC 取消执行失败", error);
                        LOG.error("JDBC 取消执行失败 requestId={} type={}", observation.requestId(), error.getClass().getName());
                    } finally {
                        try {
                            call.close();
                        } finally {
                            cancellation.complete(null);
                        }
                    }
                });
                thread.start();
            } catch (RuntimeException | Error error) {
                // 调度失败也完成等待信号，不能让语句关闭永久等待一个从未启动的任务。
                cancellationFailure = new SQLException("无法调度 JDBC 取消任务", error);
                call.failed();
                try {
                    call.close();
                } finally {
                    cancellation.complete(null);
                }
                throw error;
            }
        }

        @Override
        public void close() {
            CompletableFuture<Void> pending;
            synchronized (QueryCancellation.this) {
                finished.countDown();
                if (active == this) active = null;
                pending = cancellation;
            }
            // 保持语句仍然打开直到取消调用退出；绝不能让取消任务追到下一次连接借用。
            if (pending != null) pending.join();
        }
    }
}
