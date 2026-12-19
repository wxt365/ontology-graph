package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;
import java.util.SortedMap;

import org.ontograph.workbench.QueryHistoryMaintenance;
import org.ontograph.workbench.ReachabilityAssets;
import org.ontograph.workbench.LocalAnalysisAssets;
import org.ontograph.workbench.WeightedPathAssets;

/**
 * 导入边界的显式确认；声明由部署方提供，不冒充对运行节点版本的检测。
 */
final class SnapshotImport {
    private static final Set<String> SUPPORTED = Set.of(QueryHistoryMaintenance.CAPABILITY, ReachabilityAssets.CAPABILITY,
            WeightedPathAssets.CAPABILITY, LocalAnalysisAssets.CAPABILITY);

    private SnapshotImport() {
    }

    static MetadataSnapshots.ImportReview review(SortedMap<String, byte[]> values) throws IOException {
        var required = MetadataSnapshots.manifest(values).requiredCapabilities();
        return new MetadataSnapshots.ImportReview(MetadataSnapshots.report(values), required, !required.isEmpty());
    }

    /**
     * 从实际正文推导能力，旧格式包即使没有能力字段也不能绕过确认。
     */
    static void authorize(SortedMap<String, byte[]> values, MetadataSnapshots.ImportApproval approval)
            throws IOException {
        var manifest = MetadataSnapshots.manifest(values);
        if (approval == null) {
            if (!manifest.requiredCapabilities().isEmpty()) {
                throw new IOException("含新格式文档的快照需要确认目标读取能力及快照摘要，请先执行import-review");
            }
            return;
        }
        if (!approval.snapshotDigest().equals(manifest.digest())) {
            throw new IOException("导入确认与当前快照摘要不一致，请重新审查");
        }
        if (!SUPPORTED.containsAll(approval.confirmedCapabilities())
                || !approval.confirmedCapabilities().containsAll(manifest.requiredCapabilities())) {
            throw new IOException("导入确认缺少所需读取能力或包含未知能力");
        }
    }

    /**
     * 源包不能兼作状态目录；规范化父路径后再判断，拒绝符号链接及源包内/祖先目标。
     */
    static Path fileTarget(Path bundle, Path target) throws IOException {
        Path source = bundle.toRealPath();
        Path requested = target.toAbsolutePath().normalize();
        if (requested.getParent() == null) throw new IOException("导入目标不能为文件系统根目录");
        Path absolute = requested.getParent().toRealPath().resolve(requested.getFileName());
        if (Files.isSymbolicLink(absolute)) throw new IOException("导入状态目录不能为符号链接");
        if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) absolute = absolute.toRealPath();
        if (absolute.startsWith(source) || source.startsWith(absolute)) {
            throw new IOException("导入目标必须是源包之外的独立状态目录");
        }
        return absolute;
    }
}
