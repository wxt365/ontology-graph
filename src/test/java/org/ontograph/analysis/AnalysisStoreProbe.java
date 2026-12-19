package org.ontograph.analysis;

import java.nio.file.Path;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 独立JVM回读，防止Map迭代随机种子变化破坏持久记录摘要。 */
public final class AnalysisStoreProbe {
    public static void main(String[] args) throws Exception {
        try (var store = new AnalysisStore(Path.of(args[0]), new ObjectMapper(), AnalysisProperties.DEFAULT)) {
            System.out.println(store.find(args[1]).state());
        }
    }
}
