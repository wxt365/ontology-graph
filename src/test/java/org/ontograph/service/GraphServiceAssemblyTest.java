package org.ontograph.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.cluster.InstanceIdentity;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.metadata.Schema;
import org.ontograph.observability.QueryMetrics;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 实际Spring选择唯一正式构造入口，验证测试工厂没有变成生产装配依赖。 */
class GraphServiceAssemblyTest {
    @TempDir Path root;

    @Test void spring_singleConstructorBindsStorageLimitsAndLifecycle_withoutTestFactory() throws Exception {
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        var rows = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT @@version_comment, DATABASE()")).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString(1)).thenReturn("Apache Doris test fixture");
        when(rows.getString(2)).thenReturn("example");
        var registry = new SimpleMeterRegistry();
        try {
            new ApplicationContextRunner().withUserConfiguration(GraphService.class, MetadataStorage.class)
                    .withBean(ObjectMapper.class, ObjectMapper::new)
                    .withBean(DataSource.class, () -> source)
                    .withBean(QueryMetrics.class, () -> new QueryMetrics(registry, 0))
                    .withBean(InstanceIdentity.class, InstanceIdentity::new)
                    .withPropertyValues("graph.state-dir=" + root, "graph.max-concurrent-queries=1",
                            "graph.query.max-result-rows=3", "graph.query.max-row-bytes=64B",
                            "graph.query.max-result-bytes=256B", "graph.query.timeout-seconds=37",
                            "graph.query.max-list-values=2", "graph.query.max-final-parameters=1",
                            "graph.query.max-final-cells=7", "graph.reachability.max-sources=2")
                    .run(context -> {
                        assertNull(context.getStartupFailure());
                        assertEquals(1, GraphService.class.getConstructors().length);
                        assertTrue(context.getBean(GraphService.class).schema("absent").isEmpty());
                        assertTrue(Files.isDirectory(root));
                        verify(source, times(1)).getConnection();
                        verify(statement).setQueryTimeout(5);
                        verify(connection).close();
                        assertEquals(3, context.getBean(QueryResultLimits.class).maxResultRows());
                        assertEquals(64, context.getBean(QueryResultLimits.class).maxRowBytes().toBytes());
                        // 同一正式门面使用绑定值编译和截断，不只验证配置Bean本身。
                        var query = mock(PreparedStatement.class);
                        var result = mock(ResultSet.class);
                        var metadata = mock(ResultSetMetaData.class);
                        when(connection.prepareStatement(anyString())).thenReturn(query);
                        when(query.executeQuery()).thenReturn(result);
                        when(result.getMetaData()).thenReturn(metadata);
                        when(metadata.getColumnCount()).thenReturn(1);
                        var position = new AtomicInteger();
                        when(result.next()).thenAnswer(ignored -> position.incrementAndGet() <= 4);
                        when(result.getObject(1)).thenReturn("person");
                        var published = new GraphService.PublishedSchema(1,
                                Schema.load(Path.of("examples/modern/schema.json")));
                        var page = context.getBean(GraphService.class).query(published,
                                "MATCH (n:person) RETURN n.name", Map.of());
                        assertEquals(3, page.rows().size());
                        assertTrue(page.truncated());
                        verify(query).setQueryTimeout(37);
                        verify(connection).prepareStatement(argThat(sql -> sql.endsWith("LIMIT 4")));
                        verify(connection, times(2)).close();
                        var error = assertThrows(IllegalArgumentException.class,
                                () -> context.getBean(GraphService.class).query(published,
                                        "MATCH (n:person) WHERE n.name IN $names RETURN n.name",
                                        Map.of("names", List.of("a", "b", "c"))));
                        assertEquals("IN 列表最多允许 2 个值", error.getMessage());
                        var content = new org.ontograph.workbench.QueryAssets.Content("查询", "",
                                "MATCH (n:person) WHERE n.name IN $names RETURN n.name", Map.of());
                        assertEquals("IN 列表最多允许 2 个值", assertThrows(IllegalArgumentException.class,
                                () -> context.getBean(GraphService.class).validateAsset(published, content,
                                        Map.of("names", List.of("a", "b", "c")))).getMessage());
                        verify(source, times(2)).getConnection();
                        // 正式门面必须把配置传到Frontier，超限后不能再执行最终回填SQL。
                        var seedRows = mock(ResultSet.class);
                        when(query.executeQuery()).thenReturn(seedRows);
                        when(seedRows.getMetaData()).thenReturn(metadata);
                        when(seedRows.next()).thenReturn(true, false);
                        when(seedRows.getObject(1)).thenReturn("1");
                        var budgetFailure = assertThrows(org.ontograph.executor.sql.Query.TraversalLimit.class,
                                () -> context.getBean(GraphService.class).query(published,
                                        "MATCH (a:person)-[:knows*0]->(b:person) RETURN count(*)", Map.of()));
                        assertEquals("最终 SQL 绑定值", budgetFailure.limit().constraint());
                        assertEquals(1, budgetFailure.limit().maximum());
                        verify(source, times(3)).getConnection();
                        verify(seedRows).close();
                        assertEquals(2, context.getBean(org.ontograph.executor.frontier.ReachabilityLimits.class).maxSources());
                        var options = Map.of("mappingVersion", 1, "sources", java.util.Collections.nCopies(3, Map.of("elementId", "invalid")),
                                "direction", "OUT", "maxHops", 0);
                        var sourcesFailure = assertThrows(IllegalArgumentException.class,
                                () -> context.getBean(GraphService.class).query(published,
                                        "CALL algo.reachability($options)", Map.of("options", options)));
                        assertTrue(sourcesFailure.getMessage().contains("去重前最多2项"));
                        verify(source, times(3)).getConnection();
                    });
        } finally { registry.close(); }
    }
}
