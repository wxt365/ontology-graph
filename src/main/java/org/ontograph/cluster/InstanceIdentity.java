package org.ontograph.cluster;

import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * 每次启动生成新代次；HTTP执行、游标提示和成员登记使用同一标识。
 */
@Component
public final class InstanceIdentity {
    private final String id = UUID.randomUUID().toString();

    public String id() {
        return id;
    }
}
