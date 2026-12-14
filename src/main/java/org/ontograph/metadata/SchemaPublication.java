package org.ontograph.metadata;

/**
 * 工作台发布的不可变关联，随映射一起写入唯一提交点；图名称由存储路径隔离。
 */
public record SchemaPublication(String publicationId, String modelRevision, long expectedVersion) {
    public record Result(String publicationId, String modelRevision, long expectedVersion, String status,
                         Long version) {
    }

    public static void validate(SchemaPublication value) {
        if (value == null || value.expectedVersion < 0)
            throw new IllegalArgumentException("发布必须包含非负 expectedVersion");
        validateId(value.publicationId);
        validateModel(value.modelRevision);
    }

    public static void validateId(String value) {
        if (value == null || !value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("publicationId 必须是小写 UUID");
    }

    public static void validateModel(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("modelRevision 必须是 SHA-256 修订标识");
    }

    public Result result(Long version) {
        return new Result(publicationId, modelRevision, expectedVersion, version == null ? "PREPARED" : "COMMITTED", version);
    }
}
