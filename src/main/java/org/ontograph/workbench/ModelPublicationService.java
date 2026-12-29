package org.ontograph.workbench;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.WorkbenchService.Publications;
import org.ontograph.workbench.WorkbenchService.VersionModel;

/**
 * 冻结模型的发布协调与历史核验；重试只认原提交证据，不以当前版本推测结果。
 */
final class ModelPublicationService {
    private final WorkbenchStore store;
    private final GraphService graphs;
    private final ObjectMapper assetJson;
    private final PublicationImpactAnalyzer impactAnalyzer;
    private final java.util.concurrent.Semaphore comparisonSlots = new java.util.concurrent.Semaphore(1);

    ModelPublicationService(WorkbenchStore store, GraphService graphs, ObjectMapper assetJson) {
        this.store = store;
        this.graphs = graphs;
        this.assetJson = assetJson;
        this.impactAnalyzer = new PublicationImpactAnalyzer(assetJson);
    }

    WorkbenchDocuments.PublicationIntent prepare(String graph, String id, long draftRevision) throws IOException {
        return store.prepare(graph, id, draftRevision);
    }

    WorkbenchDocuments.ModelRevision model(String graph, String id) throws IOException {
        return store.model(graph, id);
    }

    /**
     * 恢复读取只根据持久化意向和映射提交记录确认，不通过“当前版本加一”推测结果。
     */
    SchemaPublication.Result publication(String graph, String id) throws IOException {
        var intent = store.intent(graph, id);
        if (intent == null)
            return null;
        var result = graphs.publication(graph, id);
        if (result == null)
            return intent.publication().result(null);
        if (!result.modelRevision().equals(intent.modelRevision())
                || result.expectedVersion() != intent.expectedVersion())
            throw new IOException("工作台发布意向与映射提交记录不一致");
        return result;
    }

    SchemaPublication.Result publish(String graph, String id, String modelRevision) throws IOException, SQLException {
        return publish(graph, id, modelRevision, null, false);
    }

    /**
     * 发布只使用冻结模型和影响报告；响应失败时按原publicationId恢复，不根据当前版本猜测结果。
     */

    SchemaPublication.Result publish(String graph, String id, String modelRevision, String reviewDigest,
                                     boolean acknowledgeImpact) throws IOException, SQLException {
        SchemaPublication.validateModel(modelRevision);
        var intent = store.intent(graph, id);
        if (intent == null)
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_NOT_FOUND, "发布意向不存在，请先准备不可变模型修订");
        if (!intent.modelRevision().equals(modelRevision))
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "publicationId 已绑定其他模型修订");
        // 已提交重试先返回提交证据；模型暂不可读不应把原提交说成未发生。
        // 页面仍须单独核验模型，才能显示完整发布成功。
        var existing = publication(graph, id);
        if (existing != null && existing.version() != null)
            return existing;
        var model = store.model(graph, modelRevision);
        WorkbenchStore.checkModel(intent, model);
        LogicalModel.requirePublishable(model.content());
        if (reviewDigest == null)
            throw new QueryAssets.ReviewRequired("首次提交前必须生成并确认完整发布差异和资产影响报告");
        var saved = store.review(graph, id, reviewDigest);
        if (saved == null || !saved.report().modelRevision().equals(modelRevision)
                || saved.report().expectedVersion() != intent.expectedVersion() || !saved.report().canCommit())
            throw new QueryAssets.ReviewRequired("发布影响报告不存在、关联不一致或不可提交，请重新检查");
        if (saved.report().requiresAcknowledgement() && !acknowledgeImpact)
            throw new QueryAssets.ReviewRequired("删除、身份或资产口径影响尚未确认");
        var prepared = graphs.sharedMetadata()
                ? graphs.preparePublication(graph, model.content().schema(), intent.publication(),
                model.content().editor(), saved.report().columnTypes())
                : null;
        var published = store.reviewed(graph, saved.report(), () -> {
            var committed = publication(graph, id);
            return committed != null && committed.version() != null ? graphs.schemaVersion(graph, committed.version())
                    : null;
        }, () -> prepared != null ? prepared.commit()
                : graphs.publishModel(graph, model.content().schema(), intent.publication(), model.content().editor(),
                saved.report().columnTypes()));
        return intent.publication().result(published.version());
    }

    /**
     * 对原冻结修订生成完整报告；扫描资产与源元数据均有界，超限或失败不返回可提交的半份报告。
     */
    PublicationReview.Result reviewPublication(String graph, String id, String modelRevision)
            throws IOException, SQLException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        var intent = store.intent(graph, id);
        if (intent == null)
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_NOT_FOUND, "发布意向不存在");
        if (!intent.modelRevision().equals(modelRevision))
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "发布标识绑定了其他模型修订");
        var model = store.model(graph, modelRevision);
        WorkbenchStore.checkModel(intent, model);
        var current = graphs.schema(graph).orElse(null);
        long version = current == null ? 0 : current.version();
        var old = version == 0 ? null : versionModel(graph, version);
        var inventory = store.inventory(graph, deadline);
        if (graphs.multiDatabaseEnabled()) {
            // 差异报告会呈现旧来源。对同一请求中重复引用的修订按绑定去重。
            inventory.queries().stream().map(asset -> asset.validation().bindings())
                    .distinct().forEach(graphs::requireReadable);
        }
        var inputs = new ArrayList<PublicationReview.Inspection>();
        for (var asset : inventory.queries()) {
            String key = PublicationReview.queryKey(asset.id(), asset.revision());
            inputs.add(new PublicationReview.Inspection(key, asset.content().cypher(),
                    QueryAssets.resolve(asset.content(), java.util.Map.of(), assetJson, true), asset.content()));
        }
        for (var board : inventory.boards())
            if (board.content() != null)
                for (var card : board.content().cards())
                    if (graph.equals(card.graph()) && !card.bound())
                        inputs.add(new PublicationReview.Inspection(
                                PublicationReview.cardKey(board.graph(), board.id(), card.id()), card.cypher(),
                                QueryAssets.supplied(assetJson, card.parameters()), null));
        var analysis = graphs.reviewModel(model.content(), current, inputs, deadline);
        var report = impactAnalyzer.analyze(graph, id, intent, model, current, old, inventory, analysis, version,
                validation -> store.bindingDigest(validation), value -> versionModel(graph, value));
        return store.saveReview(graph, report, deadline);
    }

    PublicationReview.Result publicationReview(String graph, String id, String digest) throws IOException {
        var result = store.review(graph, id, digest);
        if (result != null && graphs.multiDatabaseEnabled()) {
            var checked = new java.util.HashSet<org.ontograph.metadata.Schema>();
            for (var item : result.report().assets()) {
                var asset = store.query(graph, item.queryId(), item.revision());
                if (asset == null) throw new IOException("发布报告关联的查询修订缺失");
                var bindings = asset.validation().bindings();
                if (checked.add(bindings)) graphs.requireReadable(bindings);
            }
        }
        return result;
    }

    Publications publications(String graph, String after, int limit) throws IOException {
        if (limit < 1 || limit > 100)
            throw new IllegalArgumentException("limit 必须在 1 到 100 之间");
        var names = new TreeSet<>(store.intents(graph, after, limit + 1));
        boolean more = names.size() > limit;
        if (more)
            names.pollLast();
        var values = new ArrayList<SchemaPublication.Result>();
        for (String id : names) {
            var result = publication(graph, id);
            if (result == null)
                throw new IOException("发布意向在读取期间缺失");
            values.add(result);
        }
        return new Publications(List.copyOf(values), more ? names.last() : null);
    }

    /**
     * 历史版本恢复展示元数据；只有 Schema 的旧版使用基础编辑模型，不伪造历史说明。
     */
    VersionModel versionModel(String graph, long version) throws IOException {
        var published = graphs.schemaVersion(graph, version);
        var publication = graphs.publicationAtVersion(graph, version);
        if (publication == null)
            return new VersionModel(version, null, new WorkbenchDocuments.Draft(version, published.schema(),
                    new WorkbenchDocuments.Editor(java.util.Map.of(), java.util.Map.of())));
        var model = store.model(graph, publication.modelRevision());
        var intent = store.intent(graph, publication.publicationId());
        if (intent == null || !intent.publication().equals(publication))
            throw new IOException("历史映射关联的发布意向缺失或不一致");
        WorkbenchStore.checkModel(intent, model);
        if (!published.schema().equals(model.content().schema()))
            throw new IOException("历史映射与不可变模型的 Schema 不一致");
        return new VersionModel(version, model.id(), new WorkbenchDocuments.Draft(version, published.schema(),
                model.content().editor(), model.content().logical()));
    }

    /**
     * 两端均核验已提交版本及模型摘要；比较不改草稿，结果超限整份拒绝。
     */
    ModelComparison.Result compareVersions(String graph, long before, long after) throws IOException {
        if (before < 1 || after < 1)
            throw new IllegalArgumentException("对照版本必须为正整数");
        if (!comparisonSlots.tryAcquire())
            throw new Query.Busy();
        try {
            var left = versionModel(graph, before);
            var right = before == after ? left : versionModel(graph, after);
            var result = ModelComparison.compare(graph, left, right);
            if (assetJson.writeValueAsBytes(result).length > Query.MAX_RESULT_BYTES)
                throw new Query.ResultLimit("历史版本差异超过8 MiB，请缩小对照跨度或读取完整历史模型核对");
            return result;
        } finally {
            comparisonSlots.release();
        }
    }
}
