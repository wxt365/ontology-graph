package org.ontograph.workbench;

import java.util.List;

/**
 * 卡片固定引用查询修订；口径确认和候选升级均按看板revision条件提交。
 */
public final class DashboardBindings {
    private DashboardBindings() {
    }

    public record BoardSummary(String id, String title, long revision) {
    }

    public record Boards(List<BoardSummary> items, String nextAfter) {
    }

    public record Inspection(long boardRevision, String cardId, String queryId, long queryRevision, long latestRevision,
                             QueryAssets.Inspection query, boolean confirmed, boolean executable,
                             QueryAssets.Content content) {
    }

    public record Upgrade(long boardRevision, String cardId, QueryAssets.Revision previous,
                          QueryAssets.Revision candidate,
                          QueryAssets.Inspection inspection) {
    }
}
