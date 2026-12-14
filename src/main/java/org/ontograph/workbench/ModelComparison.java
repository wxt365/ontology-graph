package org.ontograph.workbench;

import java.util.ArrayList;
import java.util.List;

import org.ontograph.executor.sql.Query;

/**
 * 已提交历史之间的只读比较，不生成发布意向，不扫描当前Doris，也不猜测历史源列类型。
 */
public final class ModelComparison {
    private ModelComparison() {
    }

    public record Result(String graph, long beforeVersion, long afterVersion,
                         String beforeModelRevision, String afterModelRevision,
                         List<PublicationReview.Change> changes) {
        public Result {
            changes = List.copyOf(changes);
        }
    }

    static Result compare(String graph, WorkbenchService.VersionModel before, WorkbenchService.VersionModel after) {
        var left = before.content();
        var right = after.content();
        var changes = new ArrayList<>(PublicationReview.diff(left.schema(), left.editor(), right.schema(), right.editor()));
        changes.addAll(PublicationReview.logicalDiff(left.logical(), right.logical()));
        if (changes.size() > 4096)
            throw new Query.ResultLimit("历史版本差异最多4096项，请缩小对照跨度或读取完整历史模型核对");
        return new Result(graph, before.version(), after.version(), before.modelRevision(), after.modelRevision(), changes);
    }
}
