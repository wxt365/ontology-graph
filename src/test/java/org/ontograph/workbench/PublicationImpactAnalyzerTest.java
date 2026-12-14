package org.ontograph.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.ontograph.metadata.MappingVersionsTest;

/**
 * 影响分析在资产尚未有可用校验结果时也必须返回可解释的修复状态。
 */
class PublicationImpactAnalyzerTest {
    @Test
    void missingAssessment_marksDirectCardAsNeedsRepair() throws Exception {
        var graph = "example";
        var schema = MappingVersionsTest.schema("a");
        var editor = new WorkbenchDocuments.Editor(Map.of(), Map.of());
        var model = new WorkbenchDocuments.ModelRevision(
                "m".repeat(64),
                1,
                new WorkbenchDocuments.Draft(0L, schema, editor));
        var intent = new WorkbenchDocuments.PublicationIntent("00000000-0000-4000-8000-000000000001", model.id(), 1, 0);
        var card = new WorkbenchDocuments.Card(
                "card", "未校验卡片", graph, "MATCH (n:V) RETURN n", "{}", "table", 12, 320);
        var board = new PublicationReview.Board(
                graph,
                "default",
                1,
                new WorkbenchDocuments.Dashboard("看板", List.of(card)));
        var inventory = new PublicationReview.Inventory(List.of(), List.of(board), "digest");
        var validation = new DraftInspection.Report(true, "now", 0, List.of(), List.of());
        var analysis = new PublicationReview.Analysis(
                validation,
                Map.of(),
                Map.of(PublicationReview.cardKey(graph, "default", "card"),
                        new PublicationReview.Assessment(null, "原映射未发布")),
                Map.of());

        var report = new PublicationImpactAnalyzer(new ObjectMapper()).analyze(
                graph,
                intent.publicationId(),
                intent,
                model,
                null,
                null,
                inventory,
                analysis,
                0,
                ignored -> "ignored",
                ignored -> {
                    throw new AssertionError("没有基准版本时不应读取历史模型");
                });

        assertEquals("NEEDS_REPAIR", report.cards().getFirst().candidateStatus());
    }
}
