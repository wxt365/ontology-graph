package org.ontograph.workbench;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Objects;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.MappingStore;

/**
 * 离线快照验证入口；所有业务记录继续由各自存储的阶段1读取规则解释。
 */
public final class MetadataSnapshotValidator {
    private MetadataSnapshotValidator() {
    }

    public static void validate(Path state, Collection<String> keys) throws IOException {
        var mappings = new MappingStore(state, new ObjectMapper());
        var workbench = new WorkbenchStore(state, new ObjectMapper());
        for (String key : keys) {
            if (key.startsWith(".workbench/")) workbench.validateSnapshotDocument(key, mappings);
            else mappings.validateSnapshotDocument(key);
        }
        // 已提交工作台映射必须能解析其不可变模型和意向；纯REST发布不要求模型。
        for (String key : keys)
            if (!key.startsWith(".workbench/")) {
                String graph = org.ontograph.metadata.storage.MetadataDocuments.graphKey(key);
                var value = mappings.snapshotDocument(key);
                if (value.publication() != null) {
                    var intent = workbench.intent(graph, value.publication().publicationId());
                    if (intent == null) throw new IOException("模型发布的意向缺失：" + key);
                    WorkbenchStore.checkModel(intent, workbench.model(graph, value.publication().modelRevision()));
                    var committed = mappings.publication(graph, value.publication().publicationId());
                    var current = mappings.current(graph);
                    boolean visible = !key.startsWith(".publications/") && current != null && value.version() <= current.version();
                    if (visible && (committed == null || !Objects.equals(committed.version(), value.version())))
                        throw new IOException("已提交模型的发布索引缺失或版本不一致：" + key);
                }
            }
    }
}
