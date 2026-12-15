package org.ontograph.service;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.observability.MetadataMetrics;
import org.ontograph.observability.MetadataMetrics.Operation;
import org.ontograph.observability.MetadataMetrics.Stage;

/**
 * Doris元数据操作的统一资源作用域。
 * <p>发布、回滚、质量检查、目录读取和发布影响分析都遵循同一顺序：先认领服务额度，
 * 再借用连接，回调结束后按finally顺序归还。它不负责Cypher编译或业务结果装配，
 * 查询执行仍由 {@link DorisQueryExecution} 管理。
 */
final class DorisMetadataExecution {
    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection) throws IOException, SQLException;
    }

    @FunctionalInterface
    interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    interface CancellableWork<T> {
        T run(Connection connection, QueryCancellation cancellation) throws SQLException;
    }

    private final DataSource dataSource;
    private final QueryAdmission slots;
    private final MetadataMetrics metrics;

    DorisMetadataExecution(DataSource dataSource, Semaphore slots, MetadataMetrics metrics) {
        this(dataSource, new QueryAdmission(slots, QueryAdmissionLimits.IMMEDIATE), metrics);
    }

    DorisMetadataExecution(DataSource dataSource, QueryAdmission slots, MetadataMetrics metrics) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.slots = Objects.requireNonNull(slots);
        this.metrics = Objects.requireNonNull(metrics);
    }

    /**
     * 无需取消上下文的短元数据操作。额度不足时不借连接，统一返回QUERY_BUSY。
     */
    <T> T run(Operation operation, Work<T> work) throws IOException, SQLException {
        return execute(operation, null, work);
    }

    /**
     * 只抛SQLException的门面操作，保持现有GraphService公开异常合同。
     */
    <T> T runSql(Operation operation, SqlWork<T> work) throws SQLException {
        return executeSql(operation, null, work);
    }

    /**
     * 需要取消和截止检查的诊断操作；连接生命周期仍由本作用域统一关闭。
     */
    <T> T run(Operation operation, QueryCancellation cancellation, CancellableWork<T> work) throws SQLException {
        Objects.requireNonNull(cancellation, "取消上下文不能为空");
        return executeSql(operation, cancellation, connection -> work.run(connection, cancellation));
    }

    private <T> T executeSql(Operation operation, QueryCancellation cancellation, SqlWork<T> work)
            throws SQLException {
        try {
            return execute(operation, cancellation, work::run);
        } catch (IOException impossible) {
            // 此回调只声明SQLException，作用域本身也不执行文件I/O。
            throw new IllegalStateException("元数据SQL回调出现未声明的I/O异常", impossible);
        }
    }

    private <T> T execute(Operation operation, QueryCancellation cancellation, Work<T> work)
            throws IOException, SQLException {
        Objects.requireNonNull(work, "元数据操作不能为空");
        try (var observation = metrics.start(operation)) {
            boolean admitted = false;
            try {
                if (cancellation != null) cancellation.check();
                try (var phase = observation.phase(Stage.ADMISSION)) {
                    slots.acquire(cancellation);
                    admitted = true;
                    phase.success();
                }
                Connection connection;
                try (var phase = observation.phase(Stage.ACQUIRE)) {
                    connection = dataSource.getConnection();
                    phase.success();
                }
                T result;
                // 资源包装只测量close，不代理JDBC；try-with-resources保留原异常及关闭抑制异常。
                try (var resource = new ObservedConnection(connection, observation)) {
                    try (var phase = observation.phase(Stage.EXECUTE)) {
                        if (cancellation != null) cancellation.check();
                        result = work.run(connection);
                        phase.success();
                    }
                }
                observation.success();
                return result;
            } catch (IOException | SQLException | RuntimeException | Error error) {
                observation.failed(error, cancellation != null && cancellation.isCancelled());
                throw error;
            } finally {
                if (admitted) slots.release();
            }
        }
    }

    private record ObservedConnection(Connection connection, MetadataMetrics.Scope observation)
            implements AutoCloseable {
        @Override
        public void close() throws SQLException {
            try (var phase = observation.phase(Stage.RELEASE)) {
                connection.close();
                phase.success();
            }
        }
    }
}
