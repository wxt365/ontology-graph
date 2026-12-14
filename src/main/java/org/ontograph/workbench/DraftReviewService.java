package org.ontograph.workbench;

import java.io.IOException;
import java.sql.SQLException;

import org.ontograph.quality.DataQuality;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.WorkbenchService.DraftValidation;
import org.ontograph.workbench.WorkbenchService.DraftPreview;
import org.ontograph.workbench.WorkbenchService.DraftQuality;
import org.ontograph.workbench.WorkbenchService.DraftReviews;

/**
 * 草稿检查、预览和质量报告均绑定冻结修订，读取报告不重新执行检查或创建发布意向。
 */
final class DraftReviewService {
    private final WorkbenchStore store;
    private final GraphService graphs;

    DraftReviewService(WorkbenchStore store, GraphService graphs) {
        this.store = store;
        this.graphs = graphs;
    }

    DraftValidation validateDraft(String graph, long revision) throws IOException, SQLException {
        var model = store.capture(graph, revision);
        var report = graphs.inspectDraft(model.content());
        store.report("validation", graph, model.id(), report);
        return new DraftValidation(model.draftRevision(), model.id(), model.content().baseVersion(), report);
    }

    DraftPreview previewDraft(String graph, long revision, DataQuality.Target target, String label, int limit) throws IOException, SQLException {
        var model = store.capture(graph, revision);
        var result = graphs.preview(graph, model, target, label, limit);
        return new DraftPreview(model.draftRevision(), model.id(), model.content().baseVersion(), target, label, limit,
                (target == DataQuality.Target.VERTEX ? model.content().schema().vertices() : model.content().schema().edges()).get(label),
                result.columns(), result.rows().stream().limit(limit).toList(), result.truncated() || result.rows().size() > limit);
    }

    DraftQuality qualityDraft(String graph, long revision, DataQuality.Options options) throws IOException, SQLException {
        var model = store.capture(graph, revision);
        var report = graphs.draftQuality(model.content(), options);
        String checkedAt = java.time.Instant.now().toString();
        store.report("quality", graph, model.id(), new DraftInspection.QualityReport(checkedAt, options, report));
        return new DraftQuality(model.draftRevision(), model.id(), model.content().baseVersion(), checkedAt, options, report);
    }

    DraftReviews draftReviews(String graph, long revision) throws IOException {
        var model = store.captured(graph, revision);
        if (model == null) return new DraftReviews(revision, null, null, null);
        return reviews(graph, model);
    }

    DraftReviews modelReviews(String graph, String id) throws IOException {
        var model = store.model(graph, id);
        return model == null ? null : reviews(graph, model);
    }

    private DraftReviews reviews(String graph, WorkbenchDocuments.ModelRevision model) throws IOException {
        long revision = model.draftRevision();
        var validation = store.report("validation", graph, model.id(), DraftInspection.Report.class);
        var quality = store.report("quality", graph, model.id(), DraftInspection.QualityReport.class);
        return new DraftReviews(revision, model.id(), validation == null ? null : new DraftValidation(revision, model.id(), model.content().baseVersion(), validation),
                quality == null ? null : new DraftQuality(revision, model.id(), model.content().baseVersion(), quality.checkedAt(), quality.options(), quality.report()));
    }

}
