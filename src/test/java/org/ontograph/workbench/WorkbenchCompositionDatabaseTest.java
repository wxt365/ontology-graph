package org.ontograph.workbench;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.ontograph.metadata.storage.MetadataStorage;

/**
 * 独立可丢弃PG/MySQL各运行一次；不读取应用业务数据库配置。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class WorkbenchCompositionDatabaseTest extends WorkbenchCompositionContract {
    @Override
    MetadataStorage openStorage() {
        String url = System.getenv("GRAPH_TEST_METADATA_URL");
        if (!"true".equals(System.getenv("GRAPH_TEST_METADATA_DISPOSABLE")) || url == null || !url.contains("/graph_meta_test_"))
            throw new IllegalStateException("协作合同只能使用显式指定的graph_meta_test_测试库");
        var mode = url.startsWith("jdbc:postgresql:") ? MetadataStorage.Mode.POSTGRESQL : MetadataStorage.Mode.MYSQL;
        return new MetadataStorage(new MetadataStorage.Properties(mode, url,
                System.getenv("GRAPH_TEST_METADATA_USER"), System.getenv("GRAPH_TEST_METADATA_PASSWORD"), 4, 0, 2000, 1000, 3));
    }
}
