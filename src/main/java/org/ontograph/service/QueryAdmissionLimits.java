package org.ontograph.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 等待的是服务执行额度，不是Doris连接；数量和等待时间都必须有界。 */
@ConfigurationProperties("graph.query-admission")
public record QueryAdmissionLimits(@DefaultValue("8") int maxQueued, @DefaultValue("50") int waitTimeoutMs) {
    public static final QueryAdmissionLimits IMMEDIATE = new QueryAdmissionLimits(0, 0);

    public QueryAdmissionLimits {
        if (maxQueued < 0 || maxQueued > 1024 || waitTimeoutMs < 0 || waitTimeoutMs > 1000)
            throw new IllegalArgumentException("查询等待配置不合法：排队数0..1024、等待期限0..1000毫秒");
    }
}
