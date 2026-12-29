package org.ontograph.bolt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import org.neo4j.bolt.dbapi.BoltGraphDatabaseManagementServiceSPI;
import org.neo4j.bolt.dbapi.BoltGraphDatabaseServiceSPI;
import org.neo4j.bolt.dbapi.BoltQueryExecution;
import org.neo4j.bolt.dbapi.BoltTransaction;
import org.neo4j.graphdb.*;
import org.neo4j.internal.kernel.api.security.AuthenticationResult;
import org.neo4j.kernel.api.exceptions.Status;
import org.neo4j.kernel.database.DatabaseIdFactory;
import org.neo4j.kernel.database.DatabaseReference;
import org.neo4j.kernel.database.DatabaseReferenceImpl;
import org.neo4j.kernel.database.NormalizedDatabaseName;
import org.neo4j.kernel.impl.query.QueryExecution;
import org.neo4j.kernel.impl.query.QueryExecutionConfiguration;
import org.neo4j.kernel.impl.query.QueryExecutionKernelException;
import org.neo4j.kernel.impl.query.QuerySubscriber;
import org.neo4j.values.AnyValue;
import org.neo4j.values.virtual.MapValue;

import org.ontograph.executor.QueryFailure;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.service.GraphService;
import org.ontograph.cluster.WorkAdmission;

/** 官方 Bolt 的数据库 SPI，所有业务查询仍由本项目编译并提交 Doris。 */
final class DorisBoltDatabase implements BoltGraphDatabaseManagementServiceSPI {
    private final GraphService service;
    private final Semaphore results;
    private final BoltMetrics metrics;
    private final WorkAdmission admission;

    DorisBoltDatabase(GraphService service, int maxBufferedResults) {
        this(service,maxBufferedResults,BoltMetrics.NONE);
    }
    DorisBoltDatabase(GraphService service, int maxBufferedResults, BoltMetrics metrics) {this(service,maxBufferedResults,metrics,null);}
    DorisBoltDatabase(GraphService service, int maxBufferedResults, BoltMetrics metrics, WorkAdmission admission) {
        this.admission=admission;
        this.service = service;
        this.metrics = metrics;
        results = new Semaphore(maxBufferedResults);
    }

    @Override public BoltGraphDatabaseServiceSPI database(String graph, org.neo4j.memory.MemoryTracker memory) {
        if (!BoltServer.validGraph(graph)) throw new BoltFailure(Status.Database.DatabaseNotFound, "图名称不合法");
        return new BoltGraphDatabaseServiceSPI() {
            @Override public DatabaseReference getDatabaseReference() {
                return new DatabaseReferenceImpl.Internal(new NormalizedDatabaseName(graph),
                        DatabaseIdFactory.from(graph, UUID.nameUUIDFromBytes(graph.getBytes(StandardCharsets.UTF_8))), true);
            }
            @Override public BoltTransaction beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type type,
                    org.neo4j.internal.kernel.api.security.LoginContext login,
                    org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo client,
                    List<String> bookmarks, java.time.Duration timeout, org.neo4j.boltmessages.AccessMode mode,
                    Map<String,Object> metadata, org.neo4j.boltmessages.request.connection.RoutingContext routing,
                    QueryExecutionConfiguration configuration) {
                if (login.subject().getAuthenticationResult() != AuthenticationResult.SUCCESS)
                    throw new BoltFailure(Status.Security.Unauthorized, "Bolt 认证失败");
                if (type == org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT || !bookmarks.isEmpty() || timeout != null)
                    throw BoltFailure.unsupported("当前仅支持自动提交查询，未开放显式事务、书签和事务超时参数");
                if(admission!=null&&!admission.accepting())throw new BoltFailure(Status.General.DatabaseUnavailable,"实例正在排空或暂不可接收新Bolt RUN");
                try {
                    var published = service.schema(graph).orElseThrow(() -> new BoltFailure(Status.Database.DatabaseNotFound, "图尚未发布 " + graph));
                    return new Transaction(published, login.subject().executingUser());
                } catch (org.ontograph.metadata.SourceFailure error) {
                    throw new BoltFailure(error.status() == 403 ? Status.Security.Forbidden
                            : Status.Statement.ExecutionFailed, error.code() + ": " + error.getMessage(), error);
                } catch (MetadataFailure error) {
                    var status = switch (error.reason()) {
                        case GRAPH_NOT_FOUND, VERSION_NOT_FOUND -> Status.Database.DatabaseNotFound;
                        case STORE_BUSY, STORE_UNAVAILABLE, STORE_FROZEN -> Status.General.DatabaseUnavailable;
                        case VERSION_CONFLICT -> Status.Statement.ExecutionFailed;
                    };
                    throw new BoltFailure(status, error.getMessage(), error);
                } catch (IOException error) {
                    throw new BoltFailure(Status.General.UnknownError, "读取图映射失败", error);
                }
            }
        };
    }

    private final class Transaction implements BoltTransaction {
        private final GraphService.PublishedSchema published;
        private final QueryCancellation cancellation = new QueryCancellation();
        private final String subject;
        Transaction(GraphService.PublishedSchema published, String subject) {
            this.published = published;
            this.subject = subject == null || subject.isBlank() ? "anonymous-loopback" : subject;
        }

        @Override public BoltQueryExecution executeQuery(String cypher, MapValue arguments, boolean prePopulate, QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            boolean reserved = false;
            BoltMetrics.ResultLease lease = null;
            try {
                cancellation.check();
                if (!results.tryAcquire()) {
                    metrics.rejectResult();
                    throw new BoltFailure(Status.General.DatabaseUnavailable, "待消费结果已达到上限，请先消费或丢弃结果");
                }
                reserved = true;
                lease = metrics.reserve();
                var parameters = BoltQueryParameters.decode(arguments);
                var result = service.query(published, cypher, parameters, cancellation, subject);
                cancellation.check();
                var execution = new Execution(result, subscriber, cancellation, lease);
                reserved = false; // 结果对象接管额度；其 close 负责归还。
                return execution;
            } catch (Exception error) {
                var kind = QueryFailure.classify(error, cancellation.isCancelled());
                if (kind == QueryFailure.Kind.CANCELLED)
                    throw QueryExecutionKernelException.wrapError(new BoltFailure(Status.Transaction.Terminated, "查询已取消", error));
                if (error instanceof java.sql.SQLException sql && org.ontograph.metadata.SourceFailure.denied(sql)
                        || error instanceof org.ontograph.metadata.SourceFailure source && source.status() == 403)
                    throw QueryExecutionKernelException.wrapError(new BoltFailure(Status.Security.Forbidden,
                            "SOURCE_ACCESS_DENIED", error));
                if (error instanceof BoltFailure failure) throw QueryExecutionKernelException.wrapError(failure);
                if (error instanceof org.ontograph.exploration.ElementLookup.NotFound)
                    throw QueryExecutionKernelException.wrapError(new BoltFailure(Status.Statement.EntityNotFound, error.getMessage(), error));
                if (error instanceof org.ontograph.analysis.AnalysisFailure analysis)
                    throw QueryExecutionKernelException.wrapError(new BoltFailure(
                            analysis.status() == 404 ? Status.Statement.EntityNotFound : Status.Statement.ExecutionFailed,
                            analysis.detail().code() + ": " + analysis.getMessage(), analysis));
                if (error instanceof MetadataFailure metadata) {
                    var status = switch (metadata.reason()) {
                        case GRAPH_NOT_FOUND, VERSION_NOT_FOUND -> Status.Database.DatabaseNotFound;
                        case STORE_BUSY, STORE_UNAVAILABLE, STORE_FROZEN -> Status.General.DatabaseUnavailable;
                        case VERSION_CONFLICT -> Status.Statement.ExecutionFailed;
                    };
                    throw QueryExecutionKernelException.wrapError(new BoltFailure(status, metadata.getMessage(), metadata));
                }
                var failure = switch (kind) {
                    case INVALID -> new BoltFailure(Status.Statement.ArgumentError, error.getMessage(), error);
                    case BUSY -> new BoltFailure(Status.General.DatabaseUnavailable, error.getMessage(), error);
                    case RESULT_LIMIT, TRAVERSAL_LIMIT -> new BoltFailure(Status.Statement.ExecutionFailed, error.getMessage(), error);
                    case TIMEOUT -> new BoltFailure(Status.Transaction.TransactionTimedOut, "Doris 查询超时", error);
                    default -> new BoltFailure(Status.General.UnknownError, "Doris 查询或结果组装失败", error);
                };
                throw QueryExecutionKernelException.wrapError(failure);
            } finally {
                if (reserved) {
                    if (lease != null) lease.close();
                    results.release();
                }
            }
        }
        @Override public void commit() {}
        @Override public void rollback() { cancellation.cancel(); }
        @Override public void close() { cancellation.cancel(); }
        @Override public void markForTermination(Status reason) { cancellation.cancel(); }
        @Override public void markForTermination() { cancellation.cancel(); }
        @Override public Optional<Status> getReasonIfTerminated() {
            return cancellation.isCancelled() ? Optional.of(Status.Transaction.Terminated) : Optional.empty();
        }
        @Override public String getBookmark() { return ""; }
    }

    /** 有界的结果缓冲。官方订阅接口控制拉取和丢弃，退出时释放额度及所有图值。 */
    private final class Execution implements BoltQueryExecution, QueryExecution {
        private final String[] fields;
        private final QuerySubscriber subscriber;
        private final QueryCancellation cancellation;
        private final BoltMetrics.ResultLease lease;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final List<Notification> notifications;
        private List<AnyValue[]> rows;
        private volatile boolean cancelled;
        private boolean completed;
        private long demand;
        private int offset;

        Execution(GraphService.Result result, QuerySubscriber subscriber, QueryCancellation cancellation, BoltMetrics.ResultLease lease) throws Exception {
            this.subscriber = subscriber;
            this.cancellation = cancellation;
            this.lease = lease;
            fields = result.columns().toArray(String[]::new);
            notifications = result.truncated() ? List.of(truncatedNotification()) : List.of();
            var values = new BoltValues();
            var converted = new ArrayList<AnyValue[]>(result.rows().size());
            // RUN 成功前验证所有值；不让不可编码的字段在部分 RECORD 发出后才暴露。
            for (var row : result.rows()) {
                cancellation.check();
                var cells = new AnyValue[row.size()];
                try {
                    for (int i = 0; i < cells.length; i++) cells[i] = values.value(row.get(i));
                } catch (IllegalArgumentException error) {
                    throw new BoltFailure(Status.Statement.TypeError,"查询结果含当前协议不支持的类型",error);
                }
                converted.add(cells);
            }
            rows = converted;
            subscriber.onResult(fields.length);
            lease.activate(rows.size());
        }
        @Override public QueryExecution queryExecution() { return this; }
        @Override public void terminate() { cancelled = true; cancellation.cancel(); }
        @Override public void cancel() { cancelled = true; }
        @Override public void close() {
            if (closed.compareAndSet(false,true)) {
                cancelled = true;
                rows = List.of();
                if (lease.close()) results.release();
            }
        }
        @Override public void request(long count) {
            if (count <= 0) throw new IllegalArgumentException("结果请求条数必须大于 0");
            demand = count;
        }
        @Override public boolean await() throws Exception {
            while (!cancelled && !closed.get() && offset < rows.size() && demand > 0) {
                cancellation.check();
                var row = rows.set(offset++, null);
                lease.consumed();
                subscriber.onRecord();
                for (int i = 0; i < row.length; i++) subscriber.onField(i,row[i]);
                subscriber.onRecordCompleted();
                demand--;
            }
            if (!completed && offset == rows.size()) {
                completed = true;
                subscriber.onResultCompleted(QueryStatistics.EMPTY);
            }
            return !cancelled && !closed.get() && offset < rows.size();
        }
        @Override public String[] fieldNames() { return fields.clone(); }
        @Override public QueryExecutionType executionType() { return QueryExecutionType.query(QueryExecutionType.QueryType.READ_ONLY); }
        @Override public ExecutionPlanDescription executionPlanDescription() { return null; }
        @Override public Iterable<Notification> getNotifications() { return notifications; }
        @Override public Iterable<GqlStatusObject> getGqlStatusObjects() { return List.of(); }
    }

    @SuppressWarnings("removal")
    private static Notification truncatedNotification() {
        return new Notification() {
            @Override public String getCode() { return "Neo.ClientNotification.Statement.TruncatedResult"; }
            @Override public String getTitle() { return "结果已截断"; }
            @Override public String getDescription() {
                return "结果超过graph.query.max-result-rows配置的行数上限，已截断；请设置过滤条件或较小LIMIT";
            }
            @Override public SeverityLevel getSeverity() { return SeverityLevel.WARNING; }
            @Override public InputPosition getPosition() { return InputPosition.empty; }
        };
    }
}
