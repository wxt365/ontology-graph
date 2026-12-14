package org.ontograph.observability;

import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.metadata.storage.FileReaderFloor;

import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * 读取要求及存储结构的健康校验；进程存活状态仍独立。
 */
@Component("metadataHealthIndicator")
public final class MetadataHealthIndicator implements HealthIndicator {
    private final MetadataStorage storage;
    private final Path root;

    public MetadataHealthIndicator(MetadataStorage storage) {
        this(storage, Path.of(".ontograph/schemas"));
    }

    @Autowired
    public MetadataHealthIndicator(MetadataStorage storage, @Value("${graph.state-dir:.ontograph/schemas}") Path root) {
        this.storage = storage;
        this.root = root;
    }

    @Override
    public Health health() {
        try {
            if (storage.database() != null) storage.database().verify();
            else FileReaderFloor.verify(root);
            return Health.up().build();
        } catch (RuntimeException error) {
            return Health.down().build();
        }
    }
}
