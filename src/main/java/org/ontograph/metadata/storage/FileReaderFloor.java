package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;

import static java.nio.file.StandardOpenOption.READ;

/**
 * FILE部署的持久读取要求；显式启用，不随业务快照复制，不缓存校验结果。
 */
public final class FileReaderFloor {
    static final String MARKER = ".metadata-reader-floor";
    private static final int MAX_BYTES = 8192;
    private static final ObjectMapper JSON = Schema.strictMapper(new ObjectMapper());

    private FileReaderFloor() {
    }

    public record Status(boolean enabled, int format, List<String> requiredCapabilities) {
        public Status {
            requiredCapabilities = List.copyOf(requiredCapabilities);
        }
    }

    public record Enabled(Status floor, boolean reused) {
    }

    private record Requirement(int format, List<String> requiredCapabilities) {
    }

    /**
     * 诊断入口要求目录已存在；业务构造时允许尚未创建的空FILE目录。
     */
    public static Status status(Path root) throws IOException {
        return read(realDirectory(root));
    }

    /**
     * 业务错误只返回固定存储不可用原因，不向HTTP/Bolt暴露路径或未知能力内容。
     */
    public static void verify(Path root) {
        try {
            read(root);
        } catch (IOException | IllegalArgumentException error) {
            throw new MetadataFailure(MetadataFailure.Reason.STORE_UNAVAILABLE,
                    "FILE读取要求不可确认或不受当前程序支持，停止访问元数据");
        }
    }

    public static Enabled enable(Path state, String token, String capability) throws IOException {
        MetadataMaintenance.validateToken(token);
        MetadataReaderFloor.validateCapability(capability);
        Path root = realDirectory(state);
        try (var permit = MetadataMaintenance.exclusive(root)) {
            MetadataMaintenance.requireFrozen(MetadataMaintenance.fileStatus(root), token);
            FileQueryExpiration.requireSettled(root);
            var current = read(root);
            if (current.requiredCapabilities().contains(capability)) {
                // 上次原子替换已完成而目录同步响应未知时，重读后补做同步，不改写要求。
                force(root);
                return new Enabled(current, true);
            }
            // 多种合同可同时存在，增加要求时保留既有能力，不将旧标记误当作本次已启用。
            var required = new ArrayList<>(current.requiredCapabilities());
            required.add(capability);
            required.sort(String::compareTo);
            MetadataDocuments.writeAtomically(root.resolve(MARKER), JSON.writeValueAsBytes(new Requirement(1, required)));
            return new Enabled(read(root), false);
        }
    }

    private static Path realDirectory(Path root) throws IOException {
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("FILE读取门槛要求已存在的真实状态目录");
        return root.toRealPath();
    }

    private static Status read(Path root) throws IOException {
        Path marker = root.resolve(MARKER);
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(marker, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return new Status(false, 1, List.of());
        }
        if (!attributes.isRegularFile() || attributes.size() > MAX_BYTES)
            throw new IOException("FILE读取门槛文件类型或大小不合法");
        byte[] bytes;
        // 大小检查后仍有界读取，且不跟随被替换为符号链接的标记。
        try (var input = Files.newInputStream(marker, READ, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("FILE读取门槛超过读取上限");
        var value = JSON.readTree(bytes);
        if (value == null || !value.isObject() || value.size() != 2
                || !value.has("format") || !value.get("format").isInt() || value.get("format").intValue() != 1
                || !value.has("requiredCapabilities") || !value.get("requiredCapabilities").isArray()
                || value.get("requiredCapabilities").isEmpty() || value.get("requiredCapabilities").size() > 128)
            throw new IOException("FILE读取门槛格式或能力要求不合法");
        var required = new ArrayList<String>();
        for (var item : value.get("requiredCapabilities")) {
            if (!item.isTextual() || required.contains(item.textValue()))
                throw new IOException("FILE读取能力必须为无重复的字符串集合");
            MetadataReaderFloor.validateCapability(item.textValue());
            required.add(item.textValue());
        }
        return new Status(true, 1, required);
    }

    private static void force(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, READ)) {
            channel.force(true);
        }
    }
}
