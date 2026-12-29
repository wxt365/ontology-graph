package org.ontograph.exploration;

import org.ontograph.GraphFixtures;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

class ElementLookupTest {
    Schema schema(boolean composite) {
        var mapping = composite ? GraphFixtures.mapping("people", null, null, null, null, null, Map.of("name", "name"), List.of("site", "id"), null, null)
                : GraphFixtures.mapping("people", "id", null, null, null, null, Map.of("name", "name"));
        return new Schema(Map.of("Person", mapping, "Child", mapping, "Other", mapping), Map.of(), Map.of("Child", "Person"));
    }

    String id(String label, Object key) {
        return ElementLookup.scope("example") + GraphValue.elementId(false, label, key);
    }

    String raw(String text) {
        return ElementLookup.scope("example") + "v2:Person:" + Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void decode_compositeUnicodeAndEmptyComponents_preservesByteBoundariesAndSelectedMembership() {
        for (var parts : List.of(List.of("图:;😀", "9223372036854775808"), List.of("", "0"))) {
            var target = ElementLookup.decode("example", schema(true), id("Person", new GraphKey.Tuple(new ArrayList<>(parts))), "Child");
            assertEquals(parts, target.parts());
            assertEquals("Child", target.label());
            assertEquals(Set.of("Person", "Child"), target.selected(schema(true)).vertices().keySet());
        }
    }

    @Test
    void decode_wrongScopeKindLabelWidthOrEncoding_rejectsBeforeQuery() {
        var single = schema(false);
        String valid = id("Person", "a");
        for (String invalid : List.of(valid.replace(ElementLookup.scope("example"), ElementLookup.scope("other")),
                valid.replace("v:", "e:"), valid.replace("Person:", "Child:"), valid + "=", valid + ":",
                ElementLookup.scope("example") + "v:Person:_w", id("Person", new GraphKey.Tuple(List.of("a", "b"))), "x".repeat(700001)))
            assertThrows(IllegalArgumentException.class, () -> ElementLookup.decode("example", single, invalid, null));
        assertThrows(IllegalArgumentException.class, () -> ElementLookup.decode("example", single, valid, "Other"));
        assertThrows(IllegalArgumentException.class, () -> ElementLookup.decode("example", schema(true), valid, null));
        assertThrows(IllegalArgumentException.class, () -> ElementLookup.decode("example", single, null, null));
        assertEquals(List.of(""), ElementLookup.decode("example", single, id("Person", ""), null).parts());
    }

    @Test
    void decode_malformedCompositeLengthsOrTruncatedUtf8_rejectsAliasesAndTrailingBytes() {
        for (String value : List.of("k1;2;01:a1:b", "k1;2;1:图1:b", "k1;2;3:图1:bextra", "k1;2;2:a", "k1;9;0:0:", "k1;2;-1:a0:"))
            assertThrows(IllegalArgumentException.class, () -> ElementLookup.decode("example", schema(true), raw(value), null));
    }

    @Test
    void nativeValue_exactIntegersAndDecimals_enforcesRangeAndCanonicalIdentity() {
        assertEquals(new BigInteger("170141183460469231731687303715884105727"), ElementLookup.nativeValue("170141183460469231731687303715884105727", "largeint"));
        assertEquals(new BigInteger("-170141183460469231731687303715884105728"), ElementLookup.nativeValue("-170141183460469231731687303715884105728", "largeint"));
        assertEquals(new BigDecimal("123.45"), ElementLookup.nativeValue("123.45", "DECIMALV3(8,4)"));
        assertEquals("0' OR 1=1", ElementLookup.nativeValue("0' OR 1=1", "varchar(30)"));
        for (var entry : Map.of("tinyint", List.of("128", "-129", "01", "-0", "1e0"), "bigint", List.of("9223372036854775808"),
                "largeint", List.of("170141183460469231731687303715884105728", "-170141183460469231731687303715884105729"),
                "decimal(8,4)", List.of("12345", "0.00001", "1.00", "-0"), "boolean", List.of("1"), "double", List.of("1")).entrySet())
            for (String value : entry.getValue())
                assertThrows(IllegalArgumentException.class, () -> ElementLookup.nativeValue(value, entry.getKey()));
    }

    @Test
    void read_hiddenKeys_areBoundAndMissingPrimaryOrSubtypeNeverSucceeds() throws Exception {
        var schema = schema(false);
        String key = "' OR 1=1 --";
        var target = ElementLookup.decode("example", schema, id("Person", key), "Child");
        var columns = Map.of("internal.graph_demo.people", Map.of("id", "varchar(64)"));
        var calls = new ArrayList<String>();
        var value = ElementLookup.read(target.selected(schema), target, columns, new Query.ResultBudget(), plan -> {
            assertFalse(plan.sql().contains(key));
            assertEquals(List.of(key), plan.parameters());
            String label = plan.sql().contains("'Person'") ? "Person" : "Child";
            calls.add(label);
            return List.of(plan.shape().read(label.equals("Person") ? List.of(label, key) : List.of(label, key, "name")));
        });
        assertEquals(List.of("Person", "Child"), calls);
        assertEquals(List.of("Child", "Person"), value.labels());
        for (String missing : List.of("Person", "Child"))
            assertThrows(ElementLookup.NotFound.class, () -> ElementLookup.read(target.selected(schema), target, columns, new Query.ResultBudget(), plan -> {
                String label = plan.sql().contains("'Person'") ? "Person" : "Child";
                return label.equals(missing) ? List.of() : List.of(plan.shape().read(label.equals("Person") ? List.of(label, key) : List.of(label, key, "name")));
            }));
        assertThrows(SQLException.class, () -> ElementLookup.read(target.selected(schema), target, columns, new Query.ResultBudget(), plan -> {
            var row = plan.shape().read(List.of("Person", key));
            return List.of(row, row);
        }));
    }
}
