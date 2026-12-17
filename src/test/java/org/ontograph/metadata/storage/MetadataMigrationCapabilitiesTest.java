package org.ontograph.metadata.storage;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.ontograph.workbench.QueryHistoryMaintenance;
import org.ontograph.workbench.ReachabilityAssets;

import static org.junit.jupiter.api.Assertions.*;

class MetadataMigrationCapabilitiesTest {
    @Test
    void capabilities_preservesSingleDeclarationAndRejectsMalformedCombinedConfirmation() {
        String expiration = QueryHistoryMaintenance.CAPABILITY, algorithm = ReachabilityAssets.CAPABILITY;
        assertEquals(Set.of(expiration), MetadataMigration.capabilities(expiration));
        assertEquals(Set.of(expiration, algorithm), MetadataMigration.capabilities(expiration + "," + algorithm));
        for (String invalid : List.of("", ",", "unknown", expiration + ",", expiration + "," + expiration,
                " " + algorithm, algorithm + ",unknown"))
            assertThrows(IllegalArgumentException.class, () -> MetadataMigration.capabilities(invalid));
        assertThrows(IllegalArgumentException.class, () -> MetadataMigration.capabilities(null));
    }
}
