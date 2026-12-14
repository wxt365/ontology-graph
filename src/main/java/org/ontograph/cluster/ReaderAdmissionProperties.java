package org.ontograph.cluster;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 非集群FILE/共享库的读取能力检查预算；不借用已禁用的集群心跳配置。
 */
@ConfigurationProperties("graph.metadata.reader-admission")
public record ReaderAdmissionProperties(@DefaultValue("1000") long intervalMs,
                                        @DefaultValue("15000") long leaseMs) {
    public ReaderAdmissionProperties {
        if (intervalMs < 100 || intervalMs > 10000 || leaseMs < intervalMs * 3 || leaseMs > 120000)
            throw new IllegalArgumentException("读取准入检查间隔须为100到10000毫秒，租约须至少为间隔的3倍且不超过120000毫秒");
    }
}
