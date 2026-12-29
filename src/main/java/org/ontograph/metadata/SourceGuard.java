package org.ontograph.metadata;

import java.io.IOException;
import java.nio.file.Path;

import org.ontograph.metadata.storage.FileReaderFloor;
import org.ontograph.metadata.storage.MetadataStorage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/** 新位置进入草稿、作业或映射之前，检查本部署的持久读取门槛。 */
@Component
@EnableConfigurationProperties(SourcePolicy.class)
public final class SourceGuard {
    private volatile SourcePolicy policy;
    private boolean initialized;
    private final Path state;
    private final MetadataStorage storage;

    public SourceGuard(SourcePolicy policy, @Value("${graph.state-dir}") Path state, MetadataStorage storage) {
        this.policy = policy;
        this.state = state;
        this.storage = storage;
        if (policy.multiDatabaseEnabled()) requireFloor();
    }

    public synchronized SourcePolicy bind(String database) {
        if (!initialized) {
            policy = policy.bind(database);
            initialized = true;
        } else if (!policy.multiDatabaseEnabled() && !policy.allows(SourceRef.INTERNAL, database)) {
            throw new IllegalArgumentException("单库部署的 JDBC 数据库与启动配置不一致");
        }
        return policy;
    }

    public SourcePolicy policy() {
        return policy;
    }

    public void requireFloor() {
        try {
            var required = storage.database() == null
                    ? FileReaderFloor.status(state).requiredCapabilities()
                    : storage.database().readerFloor().requiredCapabilities();
            if (!required.contains(SourceRef.CAPABILITY)) throw SourceFailure.notReady();
        } catch (IOException error) {
            throw SourceFailure.notReady();
        }
    }

    public void write(Schema schema) {
        policy.check(schema);
        if (policy.multiDatabaseEnabled()) requireFloor();
    }
}
