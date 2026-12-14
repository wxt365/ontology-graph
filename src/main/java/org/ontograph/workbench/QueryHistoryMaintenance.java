package org.ontograph.workbench;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.SchemaPublication;

/**
 * 已校验完整快照上的纯计划/转换；不访问运行目录、元数据库或Doris。
 */
public final class QueryHistoryMaintenance {
    public static final String CAPABILITY = "query-history-expiration-v1";
    private static final WorkbenchCodec CODEC = new WorkbenchCodec(new ObjectMapper());

    private QueryHistoryMaintenance() {
    }

    public record Replacement(String key, String graph, String queryId, long revision, long headRevision,
                              String sourceSha256, String originalChecksum, String replacementSha256,
                              long beforeBytes, long afterBytes) {
    }

    public record Specification(int format, String requiredReader, String sourceDigest,
                                int keepLatest, String retentionId, String expiredAt,
                                int protectedByCards, List<Replacement> replacements) {
        public Specification {
            if (replacements != null) replacements = List.copyOf(replacements);
        }
    }

    public record Plan(String digest, Specification specification) {
    }

    /**
     * 时间与维护标识由调用方一次性给定，同一快照及参数可生成逐字节相同的计划。
     */
    public static Plan plan(SortedMap<String, byte[]> values, String sourceDigest, int keepLatest,
                            String retentionId, String expiredAt) throws IOException {
        if (keepLatest < 1 || keepLatest > 10000 || sourceDigest == null
                || !sourceDigest.matches("[0-9a-f]{64}") || expiredAt == null || expiredAt.length() > 64) {
            throw new IllegalArgumentException("到期计划的窗口、源摘要或时间不合法");
        }
        SchemaPublication.validateId(retentionId);
        Instant.parse(expiredAt);
        var heads = new HashMap<String, QueryAssets.Revision>();
        var pins = new HashSet<String>();
        for (var entry : values.entrySet()) {
            String key = entry.getKey();
            String[] parts = key.split("/");
            if (key.startsWith(".workbench/queries/")) {
                String id = parts[3].substring(0, parts[3].length() - 5);
                heads.put(parts[2] + "/" + id, CODEC.query(entry.getValue(), id));
            } else if (key.startsWith(".workbench/dashboards/") || key.startsWith(".workbench/boards/")) {
                var board = CODEC.document(entry.getValue(), WorkbenchDocuments.Dashboard.class);
                for (var card : board.content().cards()) {
                    if (card.bound()) pins.add(card.graph() + "/" + card.queryId() + "/" + card.queryRevision());
                }
            }
        }
        int protectedByCards = 0;
        var replacements = new ArrayList<Replacement>();
        for (var entry : values.entrySet()) {
            if (!entry.getKey().startsWith(".workbench/query-history/")) continue;
            String[] parts = entry.getKey().split("/");
            String graph = parts[2], id = parts[3];
            var record = CODEC.queryHistory(entry.getValue(), id);
            if (record.expired() != null) {
                if (record.expired().retentionId().equals(retentionId)) {
                    throw new IllegalArgumentException("维护标识已在源包使用；恢复原操作须使用原源包和原计划");
                }
                continue; // 原凭据的维护标识与时间不能被后续操作重写。
            }
            var head = heads.get(graph + "/" + id);
            long revision = record.revision();
            if (head == null || revision >= head.revision() || head.revision() - revision < keepLatest) continue;
            if (pins.contains(graph + "/" + id + "/" + revision)) {
                protectedByCards++;
                continue;
            }
            String original = CODEC.digest(record.value());
            byte[] replacement = receipt(id, revision, original, retentionId, expiredAt);
            replacements.add(new Replacement(entry.getKey(), graph, id, revision, head.revision(),
                    hash(entry.getValue()), original, hash(replacement), entry.getValue().length, replacement.length));
        }
        var specification = new Specification(1, CAPABILITY, sourceDigest, keepLatest,
                retentionId, expiredAt, protectedByCards, replacements);
        return new Plan(CODEC.digest(specification), specification);
    }

    /**
     * 应用前按同一源字节重算完整计划；篡改、旧查询头或后来新增的固定引用均不能沿用旧计划。
     */
    public static SortedMap<String, byte[]> transform(
            SortedMap<String, byte[]> values, String sourceDigest, Plan approved, String expectedDigest)
            throws IOException {
        try {
            var specification = approved == null ? null : approved.specification();
            if (expectedDigest == null || !expectedDigest.matches("[0-9a-f]{64}")
                    || specification == null || !expectedDigest.equals(approved.digest())
                    || specification.format() != 1 || !CAPABILITY.equals(specification.requiredReader())
                    || specification.replacements() == null || specification.replacements().size() > 10000
                    || !expectedDigest.equals(CODEC.digest(specification))) {
                throw new IOException("到期计划格式或确认摘要不一致");
            }
            var actual = plan(values, sourceDigest, specification.keepLatest(),
                    specification.retentionId(), specification.expiredAt());
            if (!actual.equals(approved)) throw new IOException("源快照、查询头或固定引用已变化，请重新审查到期计划");
            var result = new TreeMap<>(values);
            for (var entry : specification.replacements()) {
                byte[] replacement = receipt(entry.queryId(), entry.revision(), entry.originalChecksum(),
                        specification.retentionId(), specification.expiredAt());
                if (!hash(replacement).equals(entry.replacementSha256())) {
                    throw new IOException("到期凭据与计划摘要不一致");
                }
                result.put(entry.key(), replacement);
            }
            return result;
        } catch (IllegalArgumentException | java.time.DateTimeException error) {
            throw new IOException("到期计划参数不合法", error);
        }
    }

    private static byte[] receipt(String id, long revision, String checksum, String retentionId, String expiredAt)
            throws IOException {
        return CODEC.expiredQuery(new QueryHistoryRecord.Expiration(1, id, revision, checksum, expiredAt, retentionId));
    }

    private static String hash(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM缺少SHA-256", error);
        }
    }
}
