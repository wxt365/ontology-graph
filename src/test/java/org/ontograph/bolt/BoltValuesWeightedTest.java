package org.ontograph.bolt;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.ontograph.model.GraphValue;

class BoltValuesWeightedTest {
    @Test
    void pathWithDecimalWeightProperty_isEncodable() {
        var a = new GraphValue.Vertex("v:person:MQ", "1", List.of("person"), Map.of("name", "A"));
        var b = new GraphValue.Vertex("v:person:Mg", "2", List.of("person"), Map.of("name", "B"));
        var edge = new GraphValue.Edge("e:links:MQ", "1", "links", a.elementId(), b.elementId(), Map.of("cost", new java.math.BigDecimal("2.00")));
        assertNotNull(new BoltValues().value(new GraphValue.Path(List.of(a, b), List.of(edge))));
    }
}
