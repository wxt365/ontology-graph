package org.ontograph.parser;

import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 解析入口拆包后仍独立执行原有语法和解析资源护栏。
 */
class CypherSyntaxTest {
    @Test
    void parse_keywordNameAndRepeatedParameters_preservesSyntaxAndImmutableNames() {
        var parsed = CypherSyntax.parse("MATCH (n:Order {id:$id}) WHERE n.id=$id AND n.amount>$amount RETURN n");
        assertNotNull(parsed.statement().query());
        assertEquals(Set.of("id", "amount"), parsed.parameters());
        assertThrows(UnsupportedOperationException.class, () -> parsed.parameters().add("other"));
    }

    @Test
    void parse_invalidOrMultipleStatements_rejectsInsteadOfRecoveringPartialQuery() {
        for (String cypher : new String[]{null, " ", "CREATE (n)", "MATCH (n) RETURN n; MATCH (m) RETURN m", "MATCH (n RETURN n"})
            assertThrows(IllegalArgumentException.class, () -> CypherSyntax.parse(cypher));
    }

    @Test
    void parse_textTokensAndNesting_enforcesOriginalBudgets() {
        assertThrows(IllegalArgumentException.class, () -> CypherSyntax.parse(" ".repeat(65536) + "MATCH (n) RETURN n"));
        assertThrows(IllegalArgumentException.class, () -> CypherSyntax.parse("MATCH (n) WHERE " + "NOT ".repeat(8200) + "n.id=1 RETURN n"));
        assertThrows(IllegalArgumentException.class, () -> CypherSyntax.parse("MATCH (n) WHERE " + "(".repeat(33) + "n.id=1" + ")".repeat(33) + " RETURN n"));
    }
}
