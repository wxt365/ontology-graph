package org.ontograph.workbench;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.WorkbenchService.VersionModel;

/**
 * 计算模型发布对查询资产和看板的影响报告。
 *
 * <p>分析器只组装内存报告，不读取或写入工作台文档，也不执行发布。这样发布协调器
 * 只负责状态机和提交，影响报告的预算、状态判定及差异计算可以单独 review。
 */
final class PublicationImpactAnalyzer {
    private final ObjectMapper assetJson;

    PublicationImpactAnalyzer(ObjectMapper assetJson) {
        this.assetJson = assetJson;
    }

    PublicationReview.Report analyze(
            String graph,
            String publicationId,
            WorkbenchDocuments.PublicationIntent intent,
            WorkbenchDocuments.ModelRevision model,
            GraphService.PublishedSchema current,
            VersionModel previous,
            PublicationReview.Inventory inventory,
            PublicationReview.Analysis analysis,
            long currentVersion,
            BindingDigest bindingDigest,
            HistoricalModelLoader versionModel)
            throws IOException {
        var budget = new Query.ResultBudget();
        var queryAssets = analyzeQueryAssets(inventory.queries(), analysis, budget);
        var cards = analyzeCards(
                graph,
                currentVersion,
                inventory,
                analysis,
                queryAssets.byKey(),
                bindingDigest,
                budget);
        var changes = new ArrayList<>(PublicationReview.diff(
                current == null ? null : current.schema(),
                previous == null ? null : previous.content().editor(),
                model.content().schema(),
                model.content().editor()));
        changes.addAll(PublicationReview.logicalDiff(
                previous == null ? null : previous.content().logical(),
                model.content().logical()));

        var externalChanges = externalChanges(
                intent, current, previous, currentVersion, versionModel);
        boolean risky = changes.stream().anyMatch(PublicationReview.Change::risky)
                || queryAssets.items().stream()
                .anyMatch(item -> !item.candidateStatus().equals("READY"))
                || cards.stream().anyMatch(item -> !item.candidateStatus().equals("READY"));
        boolean valid = analysis.validation().valid();
        return new PublicationReview.Report(
                publicationId,
                model.id(),
                model.draftRevision(),
                intent.expectedVersion(),
                currentVersion,
                previous == null ? null : previous.modelRevision(),
                java.time.Instant.now().toString(),
                inventory.digest(),
                valid,
                valid && intent.expectedVersion() == currentVersion,
                risky,
                analysis.validation(),
                List.copyOf(changes),
                externalChanges,
                queryAssets.items(),
                List.copyOf(cards),
                analysis.columnTypes());
    }

    private QueryAssetAnalysis analyzeQueryAssets(
            List<QueryAssets.Revision> revisions,
            PublicationReview.Analysis analysis,
            Query.ResultBudget budget)
            throws IOException {
        var items = new ArrayList<PublicationReview.Asset>();
        var byKey = new java.util.LinkedHashMap<String, QueryAssets.Revision>();
        for (var asset : revisions) {
            String key = PublicationReview.queryKey(asset.id(), asset.revision());
            byKey.put(key, asset);
            var before = analysis.current().get(key);
            var after = analysis.candidate().get(key);
            String status = PublicationReview.status(asset, after);
            var changes = new ArrayList<PublicationReview.Change>();
            if (after != null && after.validation() != null) {
                changes.addAll(PublicationReview.diff(
                        asset.validation().bindings(),
                        null,
                        after.validation().bindings(),
                        null));
                changes.addAll(PublicationReview.typeDiff(
                        asset.validation().columnTypes(),
                        after.validation().columnTypes()));
            }
            var item = new PublicationReview.Asset(
                    asset.id(),
                    asset.revision(),
                    asset.content().name(),
                    PublicationReview.status(asset, before),
                    status,
                    PublicationReview.reason(status, after),
                    List.copyOf(changes));
            budget.addRow(List.of(
                    asset.id(),
                    asset.revision(),
                    asset.content().name(),
                    status,
                    assetJson.writeValueAsString(changes)));
            items.add(item);
        }
        return new QueryAssetAnalysis(List.copyOf(items), Map.copyOf(byKey));
    }

    private List<PublicationReview.Card> analyzeCards(
            String graph,
            long currentVersion,
            PublicationReview.Inventory inventory,
            PublicationReview.Analysis analysis,
            Map<String, QueryAssets.Revision> assets,
            BindingDigest bindingDigest,
            Query.ResultBudget budget) throws IOException {
        var cards = new ArrayList<PublicationReview.Card>();
        for (var board : inventory.boards()) {
            if (board.content() == null) {
                continue;
            }
            for (var card : board.content().cards()) {
                if (!graph.equals(card.graph())) {
                    continue;
                }
                String beforeStatus;
                String afterStatus;
                String reason;
                if (card.bound()) {
                    String key = PublicationReview.queryKey(card.queryId(), card.queryRevision());
                    var asset = assets.get(key);
                    if (asset == null) {
                        beforeStatus = "NEEDS_REPAIR";
                        afterStatus = "NEEDS_REPAIR";
                        reason = "绑定查询修订缺失";
                    } else {
                        var before = analysis.current().get(key);
                        var after = analysis.candidate().get(key);
                        beforeStatus = PublicationReview.status(asset, before);
                        afterStatus = PublicationReview.status(asset, after);
                        reason = PublicationReview.reason(afterStatus, after);
                        if (before != null
                                && before.validation() != null
                                && java.util.Objects.equals(card.confirmedVersion(), currentVersion)
                                && java.util.Objects.equals(
                                card.confirmedBinding(),
                                bindingDigest.digest(before.validation()))) {
                            beforeStatus = "CONFIRMED";
                        }
                    }
                } else {
                    String key = PublicationReview.cardKey(board.graph(), board.id(), card.id());
                    var before = analysis.current().get(key);
                    var after = analysis.candidate().get(key);
                    beforeStatus = before == null || before.validation() == null
                            ? "NEEDS_REPAIR"
                            : "READY";
                    afterStatus = PublicationReview.directStatus(before, after);
                    reason = PublicationReview.reason(afterStatus, after);
                }
                cards.add(new PublicationReview.Card(
                        board.graph(),
                        board.id(),
                        board.revision(),
                        card.id(),
                        card.title(),
                        card.queryId(),
                        card.queryRevision(),
                        beforeStatus,
                        afterStatus,
                        reason));
                budget.addRow(List.of(
                        board.graph(),
                        board.id(),
                        card.id(),
                        card.title(),
                        afterStatus,
                        reason));
            }
        }
        return cards;
    }

    private List<PublicationReview.Change> externalChanges(
            WorkbenchDocuments.PublicationIntent intent,
            GraphService.PublishedSchema current,
            VersionModel previous,
            long currentVersion,
            HistoricalModelLoader versionModel) throws IOException {
        if (intent.expectedVersion() == 0 && currentVersion > 0 && current != null) {
            return PublicationReview.diff(
                    null,
                    null,
                    current.schema(),
                    previous == null ? null : previous.content().editor());
        }
        if (intent.expectedVersion() <= 0 || intent.expectedVersion() == currentVersion) {
            return List.of();
        }
        try {
            var base = versionModel.load(intent.expectedVersion());
            return PublicationReview.diff(
                    base.content().schema(),
                    base.content().editor(),
                    current == null
                            ? new Schema(Map.of(), Map.of())
                            : current.schema(),
                    previous == null ? null : previous.content().editor());
        } catch (MetadataFailure error) {
            if (error.reason() != MetadataFailure.Reason.VERSION_NOT_FOUND) {
                throw error;
            }
            return List.of(new PublicationReview.Change(
                    "baseVersion",
                    "BASE_UNAVAILABLE",
                    "CHANGE",
                    intent.expectedVersion(),
                    currentVersion,
                    true));
        }
    }

    private record QueryAssetAnalysis(
            List<PublicationReview.Asset> items,
            Map<String, QueryAssets.Revision> byKey) {
    }

    @FunctionalInterface
    interface HistoricalModelLoader {
        VersionModel load(long version) throws IOException;
    }

    @FunctionalInterface
    interface BindingDigest {
        String digest(QueryAssets.Validation validation) throws IOException;
    }
}
