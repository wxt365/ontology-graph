package org.ontograph.metadata;

/**
 * Doris 来源目录的表列描述与分页参数校验。
 */
public final class DorisCatalog {
    private DorisCatalog() {
    }

    public record Table(String name, String type) {
    }

    public record Column(String name, String type, boolean nullable, String key, String description) {
    }

    public static void validateSearch(String search, int limit) {
        if (search == null || search.length() > 256 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("表名前缀最长 256 字符，limit 必须在 1 到 100 之间");
    }
}
