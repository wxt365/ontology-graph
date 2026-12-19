package org.ontograph.analysis;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;

/** 一个后台作业的总期限、取消、工作集估算和可观察进度，阶段期限不重新计时。 */
public final class AnalysisRun {
    private final AnalysisProperties limits;
    private final QueryCancellation cancellation;
    private final long deadline;
    private final long started = System.nanoTime();
    private final Map<String, Long> times = new TreeMap<>();
    private final Consumer<AnalysisJob.Progress> progress;
    private long vertices, edges, statements, jdbcRows, bytes;
    private long lastProgress;

    public AnalysisRun(AnalysisProperties limits, QueryCancellation cancellation, Consumer<AnalysisJob.Progress> progress) {
        this.limits = limits;
        this.cancellation = cancellation;
        cancellation.enableDiagnostics();
        this.progress = progress;
        deadline = started + TimeUnit.MILLISECONDS.toNanos(limits.timeoutMs());
    }

    public AnalysisProperties limits() { return limits; }
    public QueryCancellation cancellation() { return cancellation; }
    public long deadline() { return deadline; }

    public void check() throws SQLException {
        cancellation.check();
        if (deadline - System.nanoTime() <= 0) throw new Query.ExecutionTimeout("异步图分析总期限已耗尽", limits.timeoutMs());
    }

    public int sqlSeconds() throws SQLException {
        check();
        return (int) Math.min(limits.sqlTimeoutSeconds(), Math.max(1, (deadline - System.nanoTime() + 999999999L) / 1000000000L));
    }

    public void statement() throws SQLException { check(); statements++; publish(false); }
    public void jdbcRow() throws SQLException { check(); jdbcRows++; publish(false); }
    public void vertex() throws SQLException {
        check(); AnalysisFailure.limit("VERTICES", limits.maxVertices(), ++vertices); publish(false);
    }
    public void edge() throws SQLException {
        check(); AnalysisFailure.limit("EDGES", limits.maxEdges(), ++edges); publish(false);
    }
    public void allocate(long count) throws SQLException {
        check();
        bytes = count > Long.MAX_VALUE - bytes ? Long.MAX_VALUE : bytes + count;
        AnalysisFailure.limit("WORK_BYTES", limits.maxWorkBytes().toBytes(), bytes);
    }

    public void stage(String stage, long nanos) {
        times.merge(stage, Math.max(0, TimeUnit.NANOSECONDS.toMillis(nanos)), Long::sum);
        publish(true);
    }

    public AnalysisJob.Progress snapshot() {
        var stages = new TreeMap<>(times);
        stages.put("elapsed", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return new AnalysisJob.Progress(vertices, edges, statements + cancellation.diagnosticExecutions(),
                jdbcRows + cancellation.diagnosticRows(), bytes, stages);
    }

    public void publish(boolean force) {
        long now = System.nanoTime();
        if (force || now - lastProgress >= 250_000_000L) {
            progress.accept(snapshot()); lastProgress = now;
        }
    }
}
