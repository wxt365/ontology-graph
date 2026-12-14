package org.ontograph.workbench;

import java.io.IOException;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.metadata.storage.MetadataSizeLimits;

import static org.ontograph.metadata.storage.MetadataSizeLimits.*;

/**
 * 工作台文档的格式、摘要与记录内关联校验；跨文档引用和CAS仍在存储事务中重核。
 */
final class WorkbenchCodec {
    // 普通文档保留原JSON合同；canonical只用于稳定摘要，避免字段顺序改变模型标识。

    private final ObjectMapper json, canonical;

    private record Snapshot(long draftRevision, WorkbenchDocuments.Draft content) {
    }

    private record ReviewSnapshot<T>(String modelRevision, T report) {
    }

    private record Review<T>(String modelRevision, String checksum, T report) {
    }

    private record SavedQuery(String checksum, QueryAssets.Revision value) {
    }

    private record ExpiredQuery(String checksum, QueryHistoryRecord.Expiration expired) {
    }

    private record InventoryData(List<QueryAssets.Revision> queries, List<PublicationReview.Board> boards) {
    }

    private record SavedReview(String digest, PublicationReview.Report report) {
    }

    WorkbenchCodec(ObjectMapper json) {
        this.json = Schema.strictMapper(json);
        // 摘要不受HTTP命名/包含配置影响，已保存修订的字节和标识必须保持。
        canonical = Schema.strictMapper(com.fasterxml.jackson.databind.json.JsonMapper.builder()
                .enable(com.fasterxml.jackson.databind.MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build());
    }

    int encodedSize(Object value) throws IOException {
        return canonical.writeValueAsBytes(value).length;
    }

    String modelId(long revision, WorkbenchDocuments.Draft draft) throws IOException {
        return digest(new Snapshot(revision, draft));
    }

    String inventoryDigest(List<QueryAssets.Revision> queries, List<PublicationReview.Board> boards) throws IOException {
        return digest(new InventoryData(queries, boards));
    }

    void validate(WorkbenchDocuments.Draft content) {
        WorkbenchDocuments.validate(content);
    }

    void validate(WorkbenchDocuments.Dashboard content) {
        WorkbenchDocuments.validate(content, json);
    }

    void validate(QueryAssets.Content content) {
        QueryAssets.validate(content, canonical);
    }

    byte[] document(WorkbenchDocuments.Document<?> value) throws IOException {
        byte[] bytes = json.writeValueAsBytes(value);
        if (bytes.length > WORKBENCH_DOCUMENT_BYTES)
            throw new IllegalArgumentException(MetadataSizeLimits.exceeded(
                    "工作台配置", WORKBENCH_DOCUMENT_BYTES, bytes.length));
        return bytes;
    }

    byte[] query(QueryAssets.Revision value) throws IOException {
        byte[] encoded = canonical.writeValueAsBytes(new SavedQuery(digest(value), value));
        if (encoded.length > WORKBENCH_REVISION_BYTES)
            throw new IllegalArgumentException(MetadataSizeLimits.exceeded(
                    "查询资产记录", WORKBENCH_REVISION_BYTES, encoded.length));
        return encoded;
    }

    /**
     * 编码器只定义凭据格式；离线计划确认与固定引用保护由QueryHistoryMaintenance负责。
     */
    byte[] expiredQuery(QueryHistoryRecord.Expiration expired) throws IOException {
        expired.validate(expired.id());
        return canonical.writeValueAsBytes(new ExpiredQuery(digest(expired), expired));
    }

    QueryHistoryRecord queryHistory(byte[] encoded, String id) throws IOException {
        if (encoded == null) return null;
        MetadataSizeLimits.checkRead(encoded, WORKBENCH_REVISION_BYTES, "查询历史");
        var mapper = QueryAssets.mapper(canonical);
        try {
            var node = mapper.readTree(encoded);
            if (node == null || !node.isObject()) throw new IOException("查询历史记录必须为JSON对象");
            if (!node.has("expired")) return new QueryHistoryRecord(query(encoded, id), null);
            MetadataSizeLimits.checkRead(encoded, EXPIRATION_MARKER_BYTES, "查询到期凭据");
            var saved = mapper.treeToValue(node, ExpiredQuery.class);
            if (saved.expired() == null) throw new IllegalArgumentException("查询到期凭据缺失");
            saved.expired().validate(id);
            if (!digest(saved.expired()).equals(saved.checksum())) {
                throw new IllegalArgumentException("查询到期凭据摘要不一致");
            }
            return new QueryHistoryRecord(null, saved.expired());
        } catch (com.fasterxml.jackson.core.JsonProcessingException
                 | IllegalArgumentException | java.time.DateTimeException error) {
            throw new IOException("查询到期凭据损坏", error);
        }
    }

    byte[] model(WorkbenchDocuments.ModelRevision value) throws IOException {
        byte[] bytes = canonical.writeValueAsBytes(value);
        if (bytes.length > WORKBENCH_REVISION_BYTES)
            throw new IllegalArgumentException(MetadataSizeLimits.exceeded(
                    "不可变模型修订", WORKBENCH_REVISION_BYTES, bytes.length));
        return bytes;
    }

    byte[] intent(WorkbenchDocuments.PublicationIntent value) throws IOException {
        return canonical.writeValueAsBytes(value);
    }

    byte[] review(String id, PublicationReview.Report value) throws IOException {
        byte[] encoded = canonical.writeValueAsBytes(new SavedReview(id, value));
        if (encoded.length > DOCUMENT_BYTES)
            throw new Query.ResultLimit(MetadataSizeLimits.exceeded(
                    "发布影响报告", DOCUMENT_BYTES, encoded.length));
        return encoded;
    }

    <T> byte[] report(String id, T report) throws IOException {
        var value = new Review<>(id, digest(new ReviewSnapshot<>(id, report)), report);
        byte[] bytes = canonical.writeValueAsBytes(value);
        if (bytes.length > DOCUMENT_BYTES)
            throw new Query.ResultLimit(MetadataSizeLimits.exceeded(
                    "草稿检查记录", DOCUMENT_BYTES, bytes.length));
        return bytes;
    }

    <T> WorkbenchDocuments.Document<T> document(byte[] bytes, Class<T> type) throws IOException {
        if (bytes == null) return null;
        MetadataSizeLimits.checkRead(bytes, WORKBENCH_DOCUMENT_BYTES, "工作台文档");
        try {
            WorkbenchDocuments.Document<T> document = json.readValue(bytes, json.getTypeFactory().constructParametricType(WorkbenchDocuments.Document.class, type));
            try {
                if (document == null || document.revision() < 1)
                    throw new IllegalArgumentException("工作台 revision 必须为正整数");
                if (document.content() instanceof WorkbenchDocuments.Draft draft) WorkbenchDocuments.validate(draft);
                else if (document.content() instanceof WorkbenchDocuments.Dashboard board)
                    WorkbenchDocuments.validate(board, json);
                else throw new IllegalArgumentException("工作台文件缺少内容");
            } catch (IllegalArgumentException error) {
                throw new IOException("工作台文件不合法", error);
            }
            return document;
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IOException("本地工作台 JSON 损坏", error);
        }
    }

    QueryAssets.Revision query(byte[] encoded, String id) throws IOException {
        if (encoded == null) return null;
        MetadataSizeLimits.checkRead(encoded, WORKBENCH_REVISION_BYTES, "查询资产");
        SavedQuery saved;
        try {
            saved = QueryAssets.mapper(canonical).readValue(encoded, SavedQuery.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IOException("查询资产JSON损坏", error);
        }
        try {
            if (saved == null || saved.value == null || !id.equals(saved.value.id()) || saved.value.revision() < 1
                    || saved.value.validation() == null || saved.value.validation().mappingVersion() < 1
                    || saved.value.validation().bindings() == null || saved.value.validation().columnTypes() == null
                    || !digest(saved.value).equals(saved.checksum))
                throw new IllegalArgumentException("查询修订摘要或关联不一致");
            QueryAssets.validate(saved.value.content(), canonical);
        } catch (IllegalArgumentException error) {
            throw new IOException("查询资产记录损坏", error);
        }
        return saved.value;
    }

    WorkbenchDocuments.ModelRevision model(byte[] bytes, String id) throws IOException {
        if (bytes == null) return null;
        MetadataSizeLimits.checkRead(bytes, WORKBENCH_REVISION_BYTES, "模型修订");
        var model = decode(bytes, WorkbenchDocuments.ModelRevision.class);
        try {
            if (model == null || !id.equals(model.id()) || model.draftRevision() < 1)
                throw new IllegalArgumentException("模型修订标识不一致");
            WorkbenchDocuments.validate(model.content());
            if (!id.equals(modelId(model.draftRevision(), model.content())))
                throw new IllegalArgumentException("模型修订内容摘要不一致");
        } catch (IllegalArgumentException error) {
            throw new IOException("不可变模型修订损坏", error);
        }
        return model;
    }

    WorkbenchDocuments.PublicationIntent intent(byte[] bytes, String id) throws IOException {
        if (bytes == null) return null;
        var value = decode(bytes, WorkbenchDocuments.PublicationIntent.class);
        try {
            if (value == null || !id.equals(value.publicationId()) || value.draftRevision() < 1)
                throw new IllegalArgumentException("发布意向标识不一致");
            SchemaPublication.validate(value.publication());
        } catch (IllegalArgumentException error) {
            throw new IOException("发布意向文件损坏", error);
        }
        return value;
    }

    PublicationReview.Result review(byte[] encoded, String publication, String id) throws IOException {
        if (encoded == null) return null;
        MetadataSizeLimits.checkRead(encoded, DOCUMENT_BYTES, "发布影响报告");
        var saved = decode(encoded, SavedReview.class);
        if (saved == null || saved.report == null || !id.equals(saved.digest) || !id.equals(digest(saved.report)) || !publication.equals(saved.report.publicationId()))
            throw new IOException("发布影响报告摘要或关联不一致");
        return new PublicationReview.Result(id, saved.report);
    }

    <T> T report(byte[] bytes, String id, Class<T> type) throws IOException {
        if (bytes == null) return null;
        MetadataSizeLimits.checkRead(bytes, DOCUMENT_BYTES, "草稿检查报告");
        Review<T> value;
        try {
            value = canonical.readValue(bytes, canonical.getTypeFactory().constructParametricType(Review.class, type));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IOException("草稿检查记录 JSON 损坏", error);
        }
        if (value == null || value.report == null || !id.equals(value.modelRevision) || !digest(new ReviewSnapshot<>(id, value.report)).equals(value.checksum))
            throw new IOException("草稿检查记录摘要或模型关联不一致");
        return value.report;
    }

    private <T> T decode(byte[] bytes, Class<T> type) throws IOException {
        try {
            return canonical.readValue(bytes, type);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IOException("本地工作台记录 JSON 损坏", error);
        }
    }

    String digest(Object value) throws IOException {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(canonical.writeValueAsBytes(value)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM 缺少 SHA-256", error);
        }
    }
}
