package org.ontograph.workbench;

import java.io.IOException;

import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.metadata.storage.MetadataDocuments;

/**
 * 工作台迁移快照的路径、摘要和跨文档引用校验器。
 *
 * <p>校验使用现有存储门面读取原文档，不通过重新保存或自动修复改变迁移内容。
 */
final class WorkbenchMigrationValidator {
    private WorkbenchMigrationValidator() {
    }

    static void validate(String key, WorkbenchStore workbench, MappingStore mappings)
            throws IOException {
        String[] parts = key.split("/");
        String graph = MetadataDocuments.graphKey(key);
        if (parts.length < 3 || !parts[0].equals(".workbench")) {
            throw new IOException("未知工作台迁移路径：" + key);
        }
        String name = parts[parts.length - 1];
        if (!name.endsWith(".json")) {
            throw new IOException("迁移文档必须为JSON：" + key);
        }
        String id = name.substring(0, name.length() - 5);
        switch (parts[1]) {
            case "drafts" -> {
                requirePath(parts.length == 3, key);
                workbench.draft(graph);
            }
            case "dashboards", "boards" -> {
                requirePath(parts.length == (parts[1].equals("boards") ? 4 : 3), key);
                var board = workbench.board(graph, parts[1].equals("boards") ? id : "default");
                for (var card : board.content().cards()) {
                    try {
                        if (card.queryId() != null
                                && workbench.query(card.graph(), card.queryId(), card.queryRevision()) == null) {
                            throw new IOException("卡片固定查询修订缺失：" + key);
                        }
                    } catch (QueryAssets.RevisionExpired error) {
                        throw new IOException("卡片固定查询修订已到期：" + key, error);
                    }
                }
            }
            case "models" -> {
                requirePath(parts.length == 4, key);
                workbench.model(graph, id);
            }
            case "publications" -> {
                requirePath(parts.length == 4, key);
                var intent = workbench.intent(graph, id);
                WorkbenchStore.checkModel(intent, workbench.model(graph, intent.modelRevision()));
                var committed = mappings.publication(graph, id);
                if (committed != null
                        && (!committed.modelRevision().equals(intent.modelRevision())
                        || committed.expectedVersion() != intent.expectedVersion())) {
                    throw new IOException("发布意向与映射关联不一致：" + key);
                }
            }
            case "queries", "query-history" -> {
                requirePath(parts.length == (parts[1].equals("queries") ? 4 : 5), key);
                String queryId = parts[1].equals("queries") ? id : parts[3];
                SchemaPublication.validateId(queryId);
                var record = workbench.querySnapshot(key, queryId);
                if (record == null) throw new IOException("查询历史记录缺失：" + key);
                if (parts[1].equals("query-history")
                        && !id.equals(Long.toString(record.revision()))) {
                    throw new IOException("查询历史修订与路径不一致：" + key);
                }
                var head = workbench.query(graph, queryId);
                if (record.expired() != null) {
                    if (head == null || record.revision() >= head.revision()) {
                        throw new IOException("到期凭据只能对应当前查询之前的已提交历史：" + key);
                    }
                    return;
                }
                var value = record.value();
                if (head != null
                        && value.revision() <= head.revision()
                        && !value.equals(workbench.query(graph, queryId, value.revision()))) {
                    throw new IOException("查询历史与当前修订不一致：" + key);
                }
                if (parts[1].equals("queries")) {
                    if (value.revision() > 10000) {
                        throw new IOException("查询历史超过迁移文档数量上限：" + key);
                    }
                    for (long revision = 1; revision < value.revision(); revision++) {
                        // 到期凭据保留连续历史槽位；普通缺失、坏摘要或错修订仍然停止迁移。
                        workbench.queryHistoryRecord(graph, queryId, revision);
                    }
                }
                // 固定映射必须仍可回读；不把当时的绑定快照改写成当前映射。
                mappings.version(graph, value.validation().mappingVersion());
            }
            case "reviews" -> {
                requirePath(parts.length == 5, key);
                if (id.equals("validation")) {
                    workbench.report(id, graph, parts[3], DraftInspection.Report.class);
                } else if (id.equals("quality")) {
                    workbench.report(id, graph, parts[3], DraftInspection.QualityReport.class);
                } else {
                    throw new IOException("未知检查报告：" + key);
                }
            }
            case "publication-reviews" -> {
                requirePath(parts.length == 5, key);
                var value = workbench.review(graph, parts[3], id);
                if (workbench.intent(graph, parts[3]) == null
                        || workbench.model(graph, value.report().modelRevision()) == null) {
                    throw new IOException("发布影响报告关联缺失：" + key);
                }
            }
            default -> throw new IOException("未知工作台文档类型：" + key);
        }
    }

    private static void requirePath(boolean valid, String key) throws IOException {
        if (!valid) {
            throw new IOException("迁移路径层级不合法：" + key);
        }
    }
}
