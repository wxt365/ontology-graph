package org.ontograph.planner;

import java.nio.file.Path;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

class GraphAnalyticsTemplatesTest {
    @Test
    void templates_compileAsSingleDorisSql_andRemainUsableAsParameterlessAssets() throws Exception {
        var json = new ObjectMapper();
        var schema = Schema.load(Path.of("examples/graph-analytics/schema.json"));
        var templates = json.readTree(Path.of("examples/graph-analytics/queries.json").toFile());
        assertEquals(6, templates.size());
        var ids = new HashSet<String>();
        for (var template : templates) {
            assertTrue(ids.add(template.path("id").asText()));
            var analysis = Compiler.analyze(schema, template.path("cypher").asText(), Map.of(),
                    Compiler.MAX_ROWS, TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT);
            assertInstanceOf(Compiler.Plan.class, analysis.query().execution());
            assertEquals(json.convertValue(template.get("columns"), List.class), analysis.query().columns());
            assertTrue(analysis.parameters().isEmpty());
            assertTrue(template.path("parameters").isObject() && template.path("parameters").isEmpty());
        }
    }
}
