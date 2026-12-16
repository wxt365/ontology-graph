package org.ontograph;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class FaultProxyTest {
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1:9030", "127.0.0.1:9030,127.0.0.2:9030,127.0.0.3:9030"})
    void jdbcUrl_singleAndMultipleEntries_preservesDatabaseAndOptions(String hosts) throws Exception {
        String original = "jdbc:mysql://" + hosts + "/graph_api_test?useSSL=false&socketTimeout=3000";
        try (var proxy = new FaultProxy(original)) {
            assertTrue(proxy.jdbcUrl(original).matches(
                    "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/graph_api_test\\?useSSL=false&socketTimeout=3000"));
            assertEquals(0, proxy.acceptedConnections());
        }
    }
}
