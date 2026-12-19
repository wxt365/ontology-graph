package org.ontograph.analysis;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/** 全图作业的实例独立资源预算；不使用在线查询的连接和并发许可。 */
@ConfigurationProperties(value = "graph.analysis", ignoreUnknownFields = false)
public record AnalysisProperties(@DefaultValue("") String stateDir,
                                 @DefaultValue("1") int workers,
                                 @DefaultValue("4") int maxQueued,
                                 @DefaultValue("128") int maxJobs,
                                 @DefaultValue("100000") int maxVertices,
                                 @DefaultValue("200000") int maxEdges,
                                 @DefaultValue("256MB") DataSize maxWorkBytes,
                                 @DefaultValue("64MB") DataSize maxResultBytes,
                                 @DefaultValue("1GB") DataSize maxDiskBytes,
                                 @DefaultValue("512KB") DataSize maxRowBytes,
                                 @DefaultValue("300000") int timeoutMs,
                                 @DefaultValue("30") int sqlTimeoutSeconds,
                                 @DefaultValue("86400000") long retentionMs,
                                 @DefaultValue("30000") int shutdownMs,
                                 @DefaultValue("1000") int pageRows) {
    public AnalysisProperties {
        if (stateDir == null || workers < 1 || workers > 8 || maxQueued < 0 || maxQueued > 128 || maxJobs < 1 || maxJobs > 10000
                || maxJobs < workers + maxQueued || maxVertices < 1 || maxVertices > 10000000
                || maxEdges < 1 || maxEdges > 20000000 || timeoutMs < 100 || timeoutMs > 3600000
                || sqlTimeoutSeconds < 1 || sqlTimeoutSeconds > 3600 || retentionMs < 1000 || retentionMs > 2592000000L
                || shutdownMs < 100 || shutdownMs > 120000 || pageRows < 1 || pageRows > 1000
                || maxWorkBytes == null || maxResultBytes == null || maxDiskBytes == null || maxRowBytes == null
                || maxRowBytes.toBytes() < 256 || maxRowBytes.toBytes() > 8L * 1024 * 1024
                || maxRowBytes.toBytes() > maxResultBytes.toBytes() || maxResultBytes.toBytes() > maxDiskBytes.toBytes()
                || maxWorkBytes.toBytes() < maxRowBytes.toBytes() || maxDiskBytes.toBytes() > (1L << 40))
            throw new IllegalArgumentException("graph.analysis数量、字节、页大小或期限预算不合法，请核对3D配置说明");
    }

    public static final AnalysisProperties DEFAULT = new AnalysisProperties("", 1, 4, 128, 100000, 200000,
            DataSize.ofMegabytes(256), DataSize.ofMegabytes(64), DataSize.ofGigabytes(1),
            DataSize.ofKilobytes(512), 300000, 30, 86400000, 30000, 1000);
}
