package org.ontograph.model;

import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;

class GraphValueTest {
    @Test
    void serialize_genericResultRows_alwaysIncludesElementType() throws Exception {
        var vertex = new GraphValue.Vertex("v:person:a", "a", List.of("person"), Map.of("name", "a"));
        var edge = new GraphValue.Edge("e:knows:e", "e", "knows", vertex.elementId(), vertex.elementId(), Map.of());
        var path = new GraphValue.Path(List.of(vertex, vertex), List.of(edge));
        var result = new GraphService.Result(1, List.of("n", "r", "p"), List.of(List.of(vertex, edge, path)), false);
        var json = new ObjectMapper();
        var tree = json.readTree(json.writeValueAsBytes(result));
        assertEquals("vertex", tree.at("/rows/0/0/type").asText());
        assertEquals("edge", tree.at("/rows/0/1/type").asText());
        assertEquals("path", tree.at("/rows/0/2/type").asText());
        assertEquals("vertex", tree.at("/rows/0/2/vertices/0/type").asText());
    }

    @Test
    void elementId_delimitersAndNumericNormalization_preserveIdentityWithoutHashes() {
        assertNotEquals(GraphValue.elementId(false, "Person", "01"), GraphValue.elementId(false, "Person", "1"));
        assertNotEquals(GraphValue.elementId(false, "Person", "x:y"), GraphValue.elementId(true, "Person", "x:y"));
        assertNotEquals(GraphValue.elementId(false, "Person", "x"), GraphValue.elementId(false, "Software", "x"));
        assertEquals(GraphValue.elementId(false, "Person", 1L),
                GraphValue.elementId(false, "Person", new java.math.BigDecimal("1.000")));
    }
}
