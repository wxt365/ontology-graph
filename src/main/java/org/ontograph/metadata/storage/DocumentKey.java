package org.ontograph.metadata.storage;

import java.util.Arrays;

/**
 * 元数据的相对文档键或命名空间；空值表示根，不包含主机文件系统语义。
 */
public record DocumentKey(String value) {
    public static final DocumentKey ROOT = new DocumentKey("");

    public DocumentKey {
        if (value == null || !value.isEmpty() && (value.length() > 512
                || !value.matches("[.a-z0-9_-]+(?:/[.a-z0-9_-]+)*")
                || Arrays.stream(value.split("/")).anyMatch(part -> part.equals(".") || part.equals(".."))))
            throw new IllegalArgumentException("元数据文档键不合法");
    }

    public DocumentKey child(String name) {
        requireDocument(name);
        return new DocumentKey(value.isEmpty() ? name : value + "/" + name);
    }

    public DocumentKey parent() {
        if (value.isEmpty()) return null;
        int index = value.lastIndexOf('/');
        return index < 0 ? ROOT : new DocumentKey(value.substring(0, index));
    }

    public String name() {
        return value.substring(value.lastIndexOf('/') + 1);
    }

    public static void requireDocument(String value) {
        if (new DocumentKey(value).value.isEmpty()) throw new IllegalArgumentException("元数据文档键不合法");
    }

    public String graph() {
        requireDocument(value);
        String[] parts = value.split("/");
        String graph;
        if (parts.length == 1) graph = parts[0].replaceFirst("\\.json$", "");
        else if (parts[0].equals(".history") || parts[0].equals(".publications")) graph = parts[1];
        else if (parts.length >= 3 && parts[0].equals(".workbench")) graph = parts[2].replaceFirst("\\.json$", "");
        else throw new IllegalArgumentException("未知的元数据文档命名空间");
        return new GraphName(graph).value();
    }

    @Override
    public String toString() {
        return value;
    }
}
