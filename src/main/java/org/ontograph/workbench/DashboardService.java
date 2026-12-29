package org.ontograph.workbench;

import java.io.IOException;
import java.sql.SQLException;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.service.GraphService;

/**
 * 看板文档、单卡口径确认及修订升级；试跑和正式采用分开，提交保留原CAS与锁范围。
 */
final class DashboardService {
    private final WorkbenchStore store;
    private final QueryAssetService queries;
    private final ObjectMapper assetJson;

    DashboardService(WorkbenchStore store, QueryAssetService queries, ObjectMapper assetJson) {
        this.store = store;
        this.queries = queries;
        this.assetJson = assetJson;
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(String graph) throws IOException {
        return store.dashboard(graph);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(String graph, long expected, WorkbenchDocuments.Dashboard content) throws IOException {
        return board(graph, "default", expected, content);
    }

    DashboardBindings.Boards boards(String graph, String after, int limit) throws IOException {
        var page = store.boards(graph, after, limit);
        return new DashboardBindings.Boards(page.items().stream().map(item -> new DashboardBindings.BoardSummary(item.id(), item.title(), item.revision())).toList(), page.nextAfter());
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(String graph, String id) throws IOException {
        return store.board(graph, id);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(String graph, String id, long expected, WorkbenchDocuments.Dashboard content) throws IOException {
        WorkbenchDocuments.validate(content, assetJson);
        var previous = store.board(graph, id);
        if ((previous == null ? 0 : previous.revision()) != expected)
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "看板revision已变化，请重读后保存");
        for (var card : content.cards())
            if (card.bound()) {
                if (!graph.equals(card.graph()))
                    throw new IllegalArgumentException("绑定查询的卡片必须属于当前看板的图");
                var asset = queries.requireQuery(graph, card.queryId(), card.queryRevision());
                QueryAssets.resolve(asset.content(), QueryAssets.supplied(assetJson, card.parameters()), assetJson, true);
                if (card.confirmedVersion() != null) {
                    var prior = previous == null ? null : previous.content().cards().stream().filter(value -> value.id().equals(card.id())).findFirst().orElse(null);
                    if (prior == null || !java.util.Objects.equals(prior.queryId(), card.queryId()) || !java.util.Objects.equals(prior.queryRevision(), card.queryRevision())
                            || !java.util.Objects.equals(prior.confirmedVersion(), card.confirmedVersion()) || !java.util.Objects.equals(prior.confirmedBinding(), card.confirmedBinding()))
                        throw new IllegalArgumentException("口径确认只能通过卡片确认或采用修订接口生成");
                }
            }
        return store.board(graph, id, expected, content);
    }

    private WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> requireBoard(String graph, String id, Long expected) throws IOException {
        var doc = store.board(graph, id);
        if (doc == null) throw new MetadataFailure(MetadataFailure.Reason.VERSION_NOT_FOUND, "看板不存在，请先保存");
        if (expected != null && doc.revision() != expected)
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "看板revision已变化，请重读后操作");
        return doc;
    }

    private static WorkbenchDocuments.Card boundCard(WorkbenchDocuments.Dashboard board, String id) {
        var card = board.cards().stream().filter(value -> value.id().equals(id)).findFirst()
                .orElseThrow(() -> new MetadataFailure(MetadataFailure.Reason.VERSION_NOT_FOUND, "卡片不存在"));
        if (!card.bound()) throw new IllegalArgumentException("该操作需要已绑定查询修订的卡片");
        return card;
    }

    private String cardParameters(WorkbenchDocuments.Card card, String overrides) throws IOException {
        var values = new java.util.LinkedHashMap<>(QueryAssets.supplied(assetJson, card.parameters()));
        values.putAll(QueryAssets.supplied(assetJson, overrides));
        return assetJson.writeValueAsString(values);
    }

    DashboardBindings.Inspection inspectCard(String graph, String board, String cardId, String overrides) throws IOException, SQLException {
        return inspectCard(graph, board, cardId, overrides, null);
    }

    DashboardBindings.Inspection inspectCard(String graph, String board, String cardId, String overrides, Long expected) throws IOException, SQLException {
        var doc = requireBoard(graph, board, expected);
        var card = boundCard(doc.content(), cardId);
        var inspection = queries.inspectQuery(graph, card.queryId(), card.queryRevision(), queries.currentMapping(graph), cardParameters(card, overrides));
        var latest = store.query(graph, card.queryId());
        boolean confirmed = java.util.Objects.equals(card.confirmedVersion(), inspection.mappingVersion()) && java.util.Objects.equals(card.confirmedBinding(), inspection.bindingDigest());
        boolean executable = inspection.status() == QueryAssets.Status.READY || inspection.status() == QueryAssets.Status.REVIEW_REQUIRED && confirmed;
        return new DashboardBindings.Inspection(doc.revision(), card.id(), card.queryId(), card.queryRevision(), latest.revision(), inspection, confirmed, executable, queries.requireQuery(graph, card.queryId(), card.queryRevision()).content());
    }

    GraphService.Result executeCard(String graph, String board, String cardId, long expected, String overrides) throws IOException, SQLException {
        return executeCard(graph, board, cardId, expected, overrides, null);
    }

    GraphService.Result executeCard(String graph, String board, String cardId, long expected, String overrides, QueryCancellation cancellation) throws IOException, SQLException {
        var doc = requireBoard(graph, board, expected);
        var card = boundCard(doc.content(), cardId);
        long version = queries.currentMapping(graph);
        String accepted = java.util.Objects.equals(card.confirmedVersion(), version) ? card.confirmedBinding() : null;
        return queries.executeQuery(graph, card.queryId(), card.queryRevision(), version, cardParameters(card, overrides), accepted, cancellation);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> confirmCard(String graph, String board, String cardId, long expected, long version, String digest, String overrides) throws IOException, SQLException {
        var doc = requireBoard(graph, board, expected);
        var card = boundCard(doc.content(), cardId);
        var inspection = queries.inspectQuery(graph, card.queryId(), card.queryRevision(), version, cardParameters(card, overrides));
        requireConfirmation(inspection, digest);
        return replaceCard(graph, board, doc, new WorkbenchDocuments.Card(card.id(), card.title(), graph, null, card.parameters(), card.view(), card.span(), card.height(), card.queryId(), card.queryRevision(), version, digest));
    }

    private static void requireConfirmation(QueryAssets.Inspection inspection, String digest) {
        if (inspection.status() == QueryAssets.Status.NEEDS_REPAIR)
            throw new QueryAssets.ReviewRequired(inspection.message());
        if (digest == null || !digest.equals(inspection.bindingDigest()))
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "映射依赖已变化，请重新检查并核对");
    }

    DashboardBindings.Upgrade previewUpgrade(String graph, String board, String cardId, long expected, long revision, String parameters) throws IOException, SQLException {
        var doc = requireBoard(graph, board, expected);
        var card = boundCard(doc.content(), cardId);
        var candidate = queries.requireQuery(graph, card.queryId(), revision);
        String selected = parameters == null ? card.parameters() : parameters;
        var inspection = queries.inspectQuery(graph, card.queryId(), revision, queries.currentMapping(graph), selected);
        return new DashboardBindings.Upgrade(doc.revision(), card.id(), queries.requireQuery(graph, card.queryId(), card.queryRevision()), candidate, inspection);
    }

    GraphService.Result trialUpgrade(String graph, String board, String cardId, long expected, long revision, long version, String parameters, String digest) throws IOException, SQLException {
        return trialUpgrade(graph, board, cardId, expected, revision, version, parameters, digest, null);
    }

    GraphService.Result trialUpgrade(String graph, String board, String cardId, long expected, long revision, long version, String parameters, String digest, QueryCancellation cancellation) throws IOException, SQLException {
        var doc = requireBoard(graph, board, expected);
        var card = boundCard(doc.content(), cardId);
        return queries.executeQuery(graph, card.queryId(), revision, version, parameters == null ? card.parameters() : parameters, digest, cancellation);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> adoptUpgrade(String graph, String board, String cardId, long expected, long revision, long version, String parameters, String digest) throws IOException, SQLException {
        var doc = requireBoard(graph, board, expected);
        var card = boundCard(doc.content(), cardId);
        String selected = parameters == null ? card.parameters() : parameters;
        var inspection = queries.inspectQuery(graph, card.queryId(), revision, version, selected);
        requireConfirmation(inspection, digest);
        return replaceCard(graph, board, doc, new WorkbenchDocuments.Card(card.id(), card.title(), graph, null, selected, card.view(), card.span(), card.height(), card.queryId(), revision, version, digest));
    }

    private WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> replaceCard(String graph, String board, WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> doc, WorkbenchDocuments.Card card) throws IOException {
        var cards = doc.content().cards().stream().map(value -> value.id().equals(card.id()) ? card : value).toList();
        var locks = new TreeSet<String>();
        locks.add(graph);
        cards.forEach(value -> locks.add(value.graph()));
        try {
            return store.coordinated(locks, () -> {
                // 候选检查在锁外访问Doris，短提交事务内重核不可变查询修订和映射指针。
                if (card.confirmedVersion() != null) queries.checkVersion(graph, card.confirmedVersion());
                if (store.query(graph, card.queryId(), card.queryRevision()) == null)
                    throw new MetadataFailure(MetadataFailure.Reason.VERSION_NOT_FOUND, "查询资产或修订不存在");
                return store.board(graph, board, doc.revision(), new WorkbenchDocuments.Dashboard(doc.content().title(), cards));
            });
        } catch (SQLException error) {
            throw new IOException("看板提交失败", error);
        }
    }

}
