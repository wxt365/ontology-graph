package org.ontograph.metadata.storage;

/**
 * 图名称在文件、共享库和业务入口采用同一约束。
 */
public record GraphName(String value) {
    public GraphName {
        if (value == null || !value.matches("[a-z][a-z0-9-]{0,63}"))
            throw new IllegalArgumentException("图名称必须以小写字母开头，仅含小写字母、数字和连字符，最长 64 个字符");
    }
}
