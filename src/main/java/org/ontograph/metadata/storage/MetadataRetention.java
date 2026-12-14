package org.ontograph.metadata.storage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 已校验迁移快照的只读保留评估。不接触运行中的存储，不提供删除或精简快照能力。
 *
 * <p>数量窗口只是审查条件；连续查询历史、发布幂等和业务引用优先于窗口。
 * 没有命中已知保护规则的旧映射也只能列为待审查候选，不能据此推断外部使用者已放弃它。
 */
public final class MetadataRetention {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_MISSING_REFERENCES = 10000;

    private MetadataRetention() {
    }

    /**
     * 显式输入窗口，不猜测天数、修改时间或生产保留策略。窗口包含当前版本。
     */
    public record Policy(int keepMappingVersions, int keepQueryRevisions) {
        public Policy {
            if (keepMappingVersions < 1 || keepMappingVersions > 10000
                    || keepQueryRevisions < 1 || keepQueryRevisions > 10000) {
                throw new IllegalArgumentException("映射和查询保留窗口必须为1到10000");
            }
        }
    }

    public enum Kind {
        MAPPING_CURRENT, MAPPING_HISTORY, PUBLICATION_INDEX, DRAFT, MODEL, PUBLICATION_INTENT,
        QUERY_CURRENT, QUERY_HISTORY, QUERY_EXPIRATION, DASHBOARD, DRAFT_REPORT, PUBLICATION_REPORT
    }

    public enum Reason {
        CURRENT_POINTER, LIVE_CONFIGURATION, RECENT_POLICY, CONTIGUOUS_QUERY_HISTORY,
        MODEL_HISTORY_CONTRACT, REPORT_HISTORY_CONTRACT, PUBLICATION_RECOVERY, UNCOMMITTED_RECOVERY,
        DRAFT_BASE_VERSION, MODEL_BASE_VERSION, PUBLICATION_VERSION, QUERY_MAPPING_VERSION,
        PINNED_QUERY_REVISION, CARD_CONFIRMED_VERSION, REPORT_REFERENCE, EXPIRATION_EVIDENCE
    }

    public enum Decision {KEEP, REVIEW_CANDIDATE}

    public record Document(String key, String graph, Kind kind, long bytes, String sha256,
                           boolean outsidePolicy, Decision decision, List<Reason> reasons) {
    }

    public record MissingReference(String source, String target, Reason reason) {
    }

    public record Report(String snapshotDigest, Policy policy,
                         boolean deletionSupported, boolean knownReferencesPresent,
                         int documents, long bytes, int reviewCandidates, long reviewCandidateBytes,
                         int retainedOutsidePolicy, List<Document> items, List<MissingReference> missingReferences) {
    }

    /**
     * 包内入口只接收MetadataSnapshots在同一批内存字节上完成校验后的快照。
     */
    static Report assess(SortedMap<String, byte[]> values, MetadataSnapshots.Manifest manifest, Policy policy)
            throws IOException {
        var scan = new Scan(values, manifest, policy);
        scan.protectRoots();
        scan.protectReferences();
        return scan.report();
    }

    private static final class Item {
        final MetadataSnapshots.Entry entry;
        final Kind kind;
        final long revision;
        final EnumSet<Reason> reasons = EnumSet.noneOf(Reason.class);
        boolean outsidePolicy;

        Item(MetadataSnapshots.Entry entry, Kind kind, long revision) {
            this.entry = entry;
            this.kind = kind;
            this.revision = revision;
        }
    }

    private static final class Scan {
        private final SortedMap<String, byte[]> values;
        private final MetadataSnapshots.Manifest manifest;
        private final Policy policy;
        private final Map<String, Item> items = new TreeMap<>();
        private final Map<String, Item> mappingHeads = new TreeMap<>();
        private final Map<String, Item> queryHeads = new TreeMap<>();
        private final List<MissingReference> missing = new ArrayList<>();

        Scan(SortedMap<String, byte[]> values, MetadataSnapshots.Manifest manifest, Policy policy)
                throws IOException {
            this.values = values;
            this.manifest = manifest;
            this.policy = policy;
            for (var entry : manifest.entries()) {
                var kind = kind(entry.key());
                var node = JSON.readTree(values.get(entry.key()));
                if (kind == Kind.QUERY_HISTORY && node.has("expired")) kind = Kind.QUERY_EXPIRATION;
                long revision = switch (kind) {
                    case MAPPING_CURRENT, MAPPING_HISTORY -> node.path("version").longValue();
                    case QUERY_CURRENT, QUERY_HISTORY -> node.path("value").path("revision").longValue();
                    case QUERY_EXPIRATION -> node.path("expired").path("revision").longValue();
                    default -> 0;
                };
                var item = new Item(entry, kind, revision);
                items.put(entry.key(), item);
                if (kind == Kind.MAPPING_CURRENT) mappingHeads.put(entry.graph(), item);
                if (kind == Kind.QUERY_CURRENT) queryHeads.put(queryGroup(entry.key()), item);
            }
        }

        void protectRoots() {
            var versions = new TreeMap<String, NavigableSet<Long>>();
            for (var item : items.values()) {
                var head = mappingHeads.get(item.entry.graph());
                if ((item.kind == Kind.MAPPING_CURRENT || item.kind == Kind.MAPPING_HISTORY)
                        && head != null && item.revision <= head.revision) {
                    versions.computeIfAbsent(item.entry.graph(), ignored -> new TreeSet<>()).add(item.revision);
                }
            }
            // 按数值选择实际存在的最新版本，不能用字典顺序，也不假设映射历史连续。
            versions.values().forEach(revisions -> {
                while (revisions.size() > policy.keepMappingVersions()) revisions.pollFirst();
            });
            for (var item : items.values()) {
                switch (item.kind) {
                    case MAPPING_CURRENT, QUERY_CURRENT -> item.reasons.add(Reason.CURRENT_POINTER);
                    case MAPPING_HISTORY -> {
                        var head = mappingHeads.get(item.entry.graph());
                        if (head == null || item.revision > head.revision) {
                            item.reasons.add(Reason.UNCOMMITTED_RECOVERY);
                        } else if (versions.get(item.entry.graph()).contains(item.revision)) {
                            item.reasons.add(Reason.RECENT_POLICY);
                        } else {
                            item.outsidePolicy = true;
                        }
                    }
                    case QUERY_HISTORY -> protectQueryHistory(item);
                    case QUERY_EXPIRATION -> item.reasons.add(Reason.EXPIRATION_EVIDENCE);
                    case PUBLICATION_INDEX, PUBLICATION_INTENT -> item.reasons.add(Reason.PUBLICATION_RECOVERY);
                    case DRAFT, DASHBOARD -> item.reasons.add(Reason.LIVE_CONFIGURATION);
                    case MODEL -> item.reasons.add(Reason.MODEL_HISTORY_CONTRACT);
                    case DRAFT_REPORT, PUBLICATION_REPORT -> item.reasons.add(Reason.REPORT_HISTORY_CONTRACT);
                }
            }
        }

        private void protectQueryHistory(Item item) {
            var head = queryHeads.get(queryGroup(item.entry.key()));
            if (head == null || item.revision > head.revision) {
                item.reasons.add(Reason.UNCOMMITTED_RECOVERY);
                return;
            }
            item.reasons.add(item.revision == head.revision
                    ? Reason.CURRENT_POINTER : Reason.CONTIGUOUS_QUERY_HISTORY);
            item.outsidePolicy = head.revision - item.revision >= policy.keepQueryRevisions();
            if (!item.outsidePolicy) item.reasons.add(Reason.RECENT_POLICY);
        }

        void protectReferences() throws IOException {
            // 逐份解析，不把整批schema、SQL、参数和JSON树再次保留在内存或写进评估结果。
            for (var item : items.values()) {
                String key = item.entry.key();
                String graph = item.entry.graph();
                var node = JSON.readTree(values.get(key));
                switch (item.kind) {
                    case MAPPING_CURRENT, MAPPING_HISTORY, PUBLICATION_INDEX -> {
                        var publication = node.path("publication");
                        if (publication.isObject()) {
                            reference(key, ".workbench/publications/" + graph + "/"
                                            + publication.path("publicationId").asText() + ".json",
                                    Reason.PUBLICATION_RECOVERY);
                            model(key, graph, publication.path("modelRevision"), Reason.PUBLICATION_RECOVERY);
                        }
                        if (item.kind == Kind.PUBLICATION_INDEX) {
                            // 旧索引需要对应的当前/历史映射判定是否提交；未来预写索引继续保留为恢复候选。
                            var head = mappingHeads.get(graph);
                            long version = node.path("version").longValue();
                            if (head != null && version <= head.revision) {
                                mapping(key, graph, version, Reason.PUBLICATION_VERSION);
                            }
                        }
                    }
                    case DRAFT, MODEL -> mapping(key, graph, node.path("content").path("baseVersion").longValue(),
                            item.kind == Kind.DRAFT ? Reason.DRAFT_BASE_VERSION : Reason.MODEL_BASE_VERSION);
                    case PUBLICATION_INTENT -> {
                        model(key, graph, node.path("modelRevision"), Reason.PUBLICATION_RECOVERY);
                        mapping(key, graph, node.path("expectedVersion").longValue(), Reason.PUBLICATION_VERSION);
                    }
                    case QUERY_CURRENT, QUERY_HISTORY -> mapping(key, graph,
                            node.path("value").path("validation").path("mappingVersion").longValue(),
                            Reason.QUERY_MAPPING_VERSION);
                    case QUERY_EXPIRATION -> { /* 凭据不保留原查询绑定，也不再固定旧映射。 */ }
                    case DASHBOARD -> protectCards(key, node.path("content").path("cards"));
                    case DRAFT_REPORT -> model(key, graph, node.path("modelRevision"), Reason.REPORT_REFERENCE);
                    case PUBLICATION_REPORT -> {
                        var report = node.path("report");
                        model(key, graph, report.path("modelRevision"), Reason.REPORT_REFERENCE);
                        model(key, graph, report.path("currentModelRevision"), Reason.REPORT_REFERENCE);
                        mapping(key, graph, report.path("currentVersion").longValue(), Reason.REPORT_REFERENCE);
                        mapping(key, graph, report.path("expectedVersion").longValue(), Reason.REPORT_REFERENCE);
                    }
                }
            }
        }

        private void protectCards(String source, JsonNode cards) throws IOException {
            for (var card : cards) {
                if (!card.path("queryId").isTextual()) continue;
                String graph = card.path("graph").asText();
                String id = card.path("queryId").asText();
                String current = ".workbench/queries/" + graph + "/" + id + ".json";
                reference(source, current, Reason.PINNED_QUERY_REVISION);
                var head = queryHeads.get(graph + "/" + id);
                long revision = card.path("queryRevision").longValue();
                String history = ".workbench/query-history/" + graph + "/" + id + "/" + revision + ".json";
                if (head == null || head.revision != revision || items.containsKey(history)) {
                    reference(source, history, Reason.PINNED_QUERY_REVISION);
                }
                mapping(source, graph, card.path("confirmedVersion").longValue(), Reason.CARD_CONFIRMED_VERSION);
            }
        }

        private void model(String source, String graph, JsonNode id, Reason reason) throws IOException {
            if (id.isTextual()) reference(source, ".workbench/models/" + graph + "/" + id.asText() + ".json", reason);
        }

        private void mapping(String source, String graph, long version, Reason reason) throws IOException {
            if (version < 1) return; // baseVersion=0表示没有已发布基准，不制造版本0引用。
            var head = mappingHeads.get(graph);
            String history = ".history/" + graph + "/" + version + ".json";
            if (head != null && head.revision == version) {
                reference(source, head.entry.key(), reason);
                if (items.containsKey(history)) reference(source, history, reason);
            } else {
                reference(source, history, reason);
            }
        }

        private void reference(String source, String target, Reason reason) throws IOException {
            var item = items.get(target);
            if (item != null) {
                item.reasons.add(reason);
            } else {
                if (missing.size() >= MAX_MISSING_REFERENCES) throw new IOException("保留评估的缺失引用超过10000项");
                missing.add(new MissingReference(source, target, reason));
            }
        }

        Report report() {
            var result = new ArrayList<Document>();
            int candidates = 0;
            long candidateBytes = 0;
            int retainedOutside = 0;
            for (var item : items.values()) {
                boolean candidate = item.reasons.isEmpty();
                if (candidate) {
                    candidates++;
                    candidateBytes += item.entry.bytes();
                } else if (item.outsidePolicy) {
                    retainedOutside++;
                }
                result.add(new Document(item.entry.key(), item.entry.graph(), item.kind, item.entry.bytes(),
                        item.entry.sha256(), item.outsidePolicy,
                        candidate ? Decision.REVIEW_CANDIDATE : Decision.KEEP, List.copyOf(item.reasons)));
            }
            return new Report(manifest.digest(), policy, false, missing.isEmpty(), result.size(), manifest.totalBytes(),
                    candidates, candidateBytes, retainedOutside, List.copyOf(result), List.copyOf(missing));
        }
    }

    private static String queryGroup(String key) {
        String[] parts = key.split("/");
        String id = parts[1].equals("queries") ? parts[3].replaceFirst("\\.json$", "") : parts[3];
        return parts[2] + "/" + id;
    }

    private static Kind kind(String key) throws IOException {
        if (!key.contains("/")) return Kind.MAPPING_CURRENT;
        String[] parts = key.split("/");
        if (parts[0].equals(".history")) return Kind.MAPPING_HISTORY;
        if (parts[0].equals(".publications")) return Kind.PUBLICATION_INDEX;
        return switch (parts[1]) {
            case "drafts" -> Kind.DRAFT;
            case "models" -> Kind.MODEL;
            case "publications" -> Kind.PUBLICATION_INTENT;
            case "queries" -> Kind.QUERY_CURRENT;
            case "query-history" -> Kind.QUERY_HISTORY;
            case "boards", "dashboards" -> Kind.DASHBOARD;
            case "reviews" -> Kind.DRAFT_REPORT;
            case "publication-reviews" -> Kind.PUBLICATION_REPORT;
            default -> throw new IOException("未知保留评估文档类型：" + key);
        };
    }
}
