package org.ontograph.service;

import java.io.IOException;
import java.nio.file.Path;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.GraphFixtures;
import org.ontograph.metadata.SourceGuard;
import org.ontograph.metadata.SourcePolicy;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.observability.QueryMetrics;

/** 测试装配只补齐默认依赖，始终调用正式构造入口，不创建第二套连接池或额度。 */
public final class GraphServiceFixture {
    private GraphServiceFixture() {}

    public static GraphService create(ObjectMapper json, Path state, DataSource source, int maximum,
                                      QueryMetrics metrics) throws IOException {
        return create(json, state, source, maximum, metrics, TraversalLimits.DEFAULT);
    }

    public static GraphService create(ObjectMapper json, Path state, DataSource source, int maximum,
                                      QueryMetrics metrics, TraversalLimits traversal) throws IOException {
        return create(json, state, source, maximum, metrics, traversal, ShortestPathLimits.DEFAULT);
    }

    public static GraphService create(ObjectMapper json, Path state, DataSource source, int maximum,
                                      QueryMetrics metrics, TraversalLimits traversal, ShortestPathLimits shortest)
            throws IOException {
        return create(json, state, source, maximum, metrics, traversal, shortest, null);
    }

    public static GraphService create(ObjectMapper json, Path state, DataSource source, int maximum,
                                      QueryMetrics metrics, TraversalLimits traversal, ShortestPathLimits shortest,
                                      MetadataStorage storage) throws IOException {
        var service = new GraphService(json, state, source, maximum, metrics, traversal, shortest,
                QueryResultLimits.DEFAULT, storage, null);
        var guard = new SourceGuard(SourcePolicy.SINGLE, state, storage);
        guard.bind(GraphFixtures.database());
        service.sources(guard);
        return service;
    }
}
