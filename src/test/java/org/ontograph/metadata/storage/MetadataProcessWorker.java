package org.ontograph.metadata.storage;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * 独立JVM持有未提交事务，父进程通过标准输入决定提交或中断。
 */
public final class MetadataProcessWorker {
    public static void main(String[] args) throws Exception {
        try (var support = new MetadataTestSupport()) {
            String graph = System.getenv("GRAPH_TEST_METADATA_GRAPH");
            support.database.transactionIo(Set.of(graph), () -> {
                support.database.write(graph, graph + ".json", "新版本".getBytes(StandardCharsets.UTF_8));
                System.out.println("METADATA_UNCOMMITTED");
                System.out.flush();
                if (System.in.read() != 'c') throw new java.io.IOException("模拟事务中断");
                return null;
            });
        }
    }
}
