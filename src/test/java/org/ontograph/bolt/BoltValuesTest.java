package org.ontograph.bolt;

import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

class BoltValuesTest {
    @Test
    void value_exactNumbers_preservesDecimalAndLargeIntegerDigits() {
        var values = new BoltValues();
        var decimal = new java.math.BigDecimal("12345678901234567890.123456789");
        var integer = new java.math.BigInteger("170141183460469231731687303715884105727");
        assertEquals(decimal.toString(), ((org.neo4j.values.storable.TextValue) values.value(decimal)).stringValue());
        assertEquals(integer.toString(), ((org.neo4j.values.storable.TextValue) values.value(integer)).stringValue());
        assertEquals(1L, ((org.neo4j.values.storable.LongValue) values.value(java.math.BigInteger.ONE)).longValue());
    }

    @Test
    void value_pathWithInvalidEndpoints_rejectsBeforeRecordsAreSent() {
        var a = new GraphValue.Vertex("v:a", "a", List.of("Person"), Map.of());
        var b = new GraphValue.Vertex("v:b", "b", List.of("Person"), Map.of());
        var edge = new GraphValue.Edge("e:x", "x", "R", "missing", b.elementId(), Map.of());
        assertThrows(IllegalArgumentException.class, () -> new BoltValues().value(new GraphValue.Path(List.of(a, b), List.of(edge))));
    }
}
