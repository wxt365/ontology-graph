package org.ontograph.service;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.ontograph.api.vo.response.QualityCheckResponse;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.MappingStore;
import org.ontograph.observability.MetadataMetrics.Operation;
import org.ontograph.quality.DataQuality;
import org.ontograph.service.GraphService.PublishedSchema;
import org.ontograph.service.GraphService.Result;
import org.ontograph.workbench.DraftInspection;
import org.ontograph.workbench.LogicalModel;
import org.ontograph.workbench.WorkbenchDocuments;

/**
 * 草稿检查、未发布预览及显式质量诊断；不推进映射版本，共用原执行资源。
 */
final class GraphQualityService {
    private final DorisMetadataExecution metadataExecution;
    private final DorisQueryExecution execution;

    GraphQualityService(DorisMetadataExecution metadataExecution, DorisQueryExecution execution) {
        this.metadataExecution = metadataExecution;
        this.execution = execution;
    }

    /**
     * 先做无连接的结构检查；只有存在可检查的映射时才认领额度并访问Doris。
     */
    DraftInspection.Report inspectDraft(WorkbenchDocuments.Draft draft) throws SQLException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var structural = LogicalModel.report(draft,
                DraftInspection.inspect(draft.schema(), draft.editor(), null, deadline, new QueryCancellation()));
        if (structural.elements().stream().noneMatch(value -> value.structure().equals("PASSED")))
            return structural;
        return metadataExecution.runSql(Operation.DRAFT_INSPECT,
                connection -> LogicalModel.report(draft, DraftInspection.inspect(draft.schema(), draft.editor(),
                        connection, deadline, new QueryCancellation())));
    }

    /**
     * 预览使用冻结模型构造独立身份作用域，不发布映射，也不推进草稿或正式版本。
     */
    Result preview(String graph, WorkbenchDocuments.ModelRevision model, DataQuality.Target target, String label,
                   int limit) throws SQLException {
        if (limit < 1 || limit > 100)
            throw new IllegalArgumentException("样例 limit 必须在 1 到 100 之间");
        var draft = model.content();
        var selected = DraftInspection.select(draft.schema(), target, label);
        var mapping = (target == DataQuality.Target.VERTEX ? selected.vertices() : selected.edges()).get(label);
        String cypher = target == DataQuality.Target.VERTEX ? "MATCH (n:" + label + ") RETURN n LIMIT " + (limit + 1)
                : "MATCH p=(a:" + mapping.from() + ")-[r:" + label + "]->(b:" + mapping.to() + ") RETURN p LIMIT "
                  + (limit + 1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        // 保留图隔离并加入冻结修订；预览身份不会与任何合法已发布图名称相同。
        var snapshot = new PublishedSchema(0, selected, "preview:" + graph + ":" + model.id());
        var cancellation = new QueryCancellation();
        return execution.query(snapshot, cypher, Map.of(), cancellation, db -> DraftInspection
                .requireValid(DraftInspection.inspect(selected, draft.editor(), db, deadline, cancellation)));
    }

    DataQuality.Report draftQuality(WorkbenchDocuments.Draft draft, DataQuality.Options options) throws SQLException {
        long started = System.nanoTime();
        var selected = DraftInspection.qualitySchema(draft.schema(), options);
        if (selected.vertices().isEmpty())
            return new DataQuality.Report(true, true, 0, 0, 0, List.of());
        var plan = DataQuality.plan(selected, options);
        if (plan.checks().isEmpty())
            return new DataQuality.Report(true, true, 0, 0, 0, List.of());
        var cancellation = new QueryCancellation();
        return metadataExecution.run(Operation.DRAFT_QUALITY, cancellation, (db, activeCancellation) -> {
            MappingStore.validateColumns(selected, db, new java.util.HashMap<>(),
                    started + TimeUnit.MILLISECONDS.toNanos(options.timeoutMs()), activeCancellation);
            return plan.execute(db, activeCancellation, started);
        });
    }

    QualityCheckResponse checkQuality(PublishedSchema published, DataQuality.Options options) throws SQLException {
        return checkQuality(published, options, new QueryCancellation());
    }

    /**
     * 显式诊断与普通查询共用并发额度；范围和规则校验完成后才借连接，不改动映射版本。
     */
    QualityCheckResponse checkQuality(PublishedSchema published, DataQuality.Options options,
                                      QueryCancellation cancellation) throws SQLException {
        if (published == null || published.version() < 1)
            throw new IllegalArgumentException("质量检查必须使用已发布的映射");
        java.util.Objects.requireNonNull(cancellation, "取消上下文不能为空");
        cancellation.check();
        long started = System.nanoTime();
        var plan = DataQuality.plan(published.schema(), options);
        return metadataExecution.run(Operation.QUALITY_CHECK, cancellation,
                (db, activeCancellation) -> QualityCheckResponse.from(published.version(),
                        plan.execute(db, activeCancellation, started)));
    }

}
