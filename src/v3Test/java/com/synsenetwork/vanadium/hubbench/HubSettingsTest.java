package com.synsenetwork.vanadium.hubbench;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class HubSettingsTest {
    private static HubSettings of(int players, int explorers, boolean survival) {
        return new HubSettings(players, 256, 15, 30, 0, 1_000, explorers, survival);
    }

    @Test
    void explorersAndTheVisitorAreAmongThePlayers() {
        assertEquals(4, of(4, 0, false).hubPlayers());
        assertEquals(3, of(4, 1, false).hubPlayers());
        assertEquals(2, of(4, 1, true).hubPlayers());
        assertEquals(11, of(16, 4, true).hubPlayers());
    }

    @Test
    void theHubWithOneExplorerHasNoOtherResultThanBefore() {
        assertFalse(of(4, 1, false).measuresEachExplorer());
        assertFalse(of(4, 0, true).measuresEachExplorer());
        assertTrue(of(4, 1, true).measuresEachExplorer());
        assertTrue(of(4, 2, false).measuresEachExplorer());
    }
}
