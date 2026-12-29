package org.ontograph.executor.sql;

import org.ontograph.GraphFixtures;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

class ResultShapeTest {
    @Test
    void read_identityChild_sharesPrimaryIdentityAndKeepsMappedProperties() throws Exception {
        var primary = GraphFixtures.mapping("messages", "id", null, null, null, null, Map.of("id", "id"));
        var child = GraphFixtures.mapping("comments", "id", null, null, null, null, Map.of("content", "content"));
        var schema = Schema.validate(new Schema(Map.of("Message", primary, "Comment", child), Map.of(), Map.of("Comment", "Message")));
        var element = new ResultShape.Element(schema, false, List.of(new ResultShape.ElementType("Comment", child)));
        var vertex = (GraphValue.Vertex) element.read(List.of("Comment", 42L, "回复"), 0);
        assertEquals(GraphValue.elementId(false, "Message", 42L), vertex.elementId());
        assertEquals(List.of("Comment", "Message"), vertex.labels());
        assertEquals(Map.of("content", "回复"), vertex.properties());
        assertThrows(IllegalStateException.class, () -> new ResultShape(List.of(element)).read(List.of("Comment")));
    }
}
