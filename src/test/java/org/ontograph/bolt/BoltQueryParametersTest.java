package org.ontograph.bolt;

import java.util.*;

import org.junit.jupiter.api.Test;
import org.neo4j.values.AnyValue;
import org.neo4j.values.storable.Values;
import org.neo4j.values.virtual.MapValue;
import org.neo4j.values.virtual.VirtualValues;

import static org.junit.jupiter.api.Assertions.*;

class BoltQueryParametersTest {
    private MapValue map(String name, AnyValue value) {
        return VirtualValues.map(new String[]{name}, new AnyValue[]{value});
    }

    @Test
    void decode_optionsStructureAndPlainParameters_areCopiedWithoutBroadeningPlannerContract() {
        var source = map("elementId", Values.stringValue("a"));
        var options = VirtualValues.map(new String[]{"mappingVersion", "sources", "direction", "maxHops"},
                new AnyValue[]{Values.longValue(1), VirtualValues.list(source), Values.stringValue("OUT"), Values.longValue(2)});
        var decoded = BoltQueryParameters.decode(map("options", options));
        assertEquals(Map.of("options", Map.of("mappingVersion", 1L, "sources", List.of(Map.of("elementId", "a")),
                "direction", "OUT", "maxHops", 2L)), decoded);
        assertThrows(UnsupportedOperationException.class, () -> decoded.put("x", 1));
        assertEquals(Map.of("ids", List.of(1L, 2L)), BoltQueryParameters.decode(map("ids", VirtualValues.list(Values.longValue(1), Values.longValue(2)))));
    }

    @Test
    void decode_deepWideAndLargePayloads_areRejectedBeforeRecursiveCopy() {
        AnyValue nested = Values.longValue(1);
        for (int i = 0; i < 8; i++) nested = map("nested", nested);
        var deep = (MapValue) nested;
        assertThrows(IllegalArgumentException.class, () -> BoltQueryParameters.decode(deep));
        var many = new AnyValue[4097]; Arrays.fill(many, Values.longValue(1));
        assertThrows(IllegalArgumentException.class, () -> BoltQueryParameters.decode(map("items", VirtualValues.list(many))));
        assertThrows(IllegalArgumentException.class, () -> BoltQueryParameters.decode(map("text", Values.stringValue("x".repeat(524288)))));
        assertThrows(IllegalArgumentException.class, () -> BoltQueryParameters.decode(map("missing", Values.NO_VALUE)));
    }
}
