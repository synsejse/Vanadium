package com.synsenetwork.vanadium.config;

import com.synsenetwork.vanadium.tick.IdleWorkers;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConfigOptionTest {
    private final VanadiumConfig config = new VanadiumConfig();

    @Test
    void parsesValuesAndRestoresInvalidOnes() {
        this.change("parallelTracking", "off");
        assertFalse(this.config.parallelTracking);
        this.change("parallelTracking", "TRUE");
        assertTrue(this.config.parallelTracking);
        this.change("isolation", "4");
        assertEquals(4, this.config.isolation);

        this.assertRefused("parallelTracking", "maybe");
        assertTrue(this.config.parallelTracking);
        this.assertRefused("isolation", "four");
        // Rejected by validate.
        this.assertRefused("isolation", "0");
        assertEquals(4, this.config.isolation);
    }

    private void change(String option, String text) {
        ConfigOption.LIVE.get(option).change(this.config, text);
    }

    private void assertRefused(String option, String text) {
        IllegalArgumentException refusal =
                assertThrows(IllegalArgumentException.class, () -> this.change(option, text), text);
        assertTrue(refusal.getMessage().startsWith(option), refusal.getMessage());
    }

    @Test
    void idleWorkersTakesOneOfItsModes() {
        this.change("idleWorkers", "HOT");
        assertEquals(IdleWorkers.HOT, this.config.idleWorkers);
        this.assertRefused("idleWorkers", "warm");
        assertEquals(IdleWorkers.HOT, this.config.idleWorkers);
    }

    /** All options but {@code workers} and the lists of types, in the order of the config. */
    @Test
    void offersWhatCanChangeWhileTheServerRuns() {
        assertEquals(List.of("enabled", "isolation", "parallelEntities", "skipFailedEntityTicks",
                "parallelBlockEntities", "parallelChunkTicks", "parallelScheduledTicks", "parallelSpawning",
                "parallelTracking", "parallelChunkPackets", "batchPackets", "leanEntityUpdates", "inputOnArrival",
                "crowdedSectionIndex", "fastPaths", "asyncLocate", "asyncPortals", "asyncPlayerIo", "carryOver",
                "idleWorkers", "slowWaveMillis"), List.copyOf(ConfigOption.LIVE.keySet()));
    }

    @Test
    void suggestsWhatAnOptionTakes() {
        assertEquals(List.of("on", "off"), ConfigOption.LIVE.get("parallelTracking").choices());
        assertEquals(List.of("balanced", "hot", "lean"), ConfigOption.LIVE.get("idleWorkers").choices());
        assertEquals(List.of(), ConfigOption.LIVE.get("isolation").choices());
    }
}
