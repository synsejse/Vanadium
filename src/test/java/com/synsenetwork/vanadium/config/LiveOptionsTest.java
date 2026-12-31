package com.synsenetwork.vanadium.config;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LiveOptionsTest {
    /** Options of every kind that a config may have, live or not. */
    @SuppressWarnings("unused")
    private static final class Fields {
        public boolean flag = true;
        public int count = 1;
        public int workers = 2;
        public String mode = "a";
        public String label = "unlisted";
        public List<String> ids = new ArrayList<>();
        public double ratio = 0.5;
        public transient boolean cached = false;
    }

    @Test
    void offersBooleanAndIntegerOptionsExceptWorkers() {
        for (String name : List.of("enabled", "parallelTracking", "isolation", "slowWaveMillis")) {
            assertTrue(LiveOptions.names().contains(name), name);
        }
        for (String name : List.of("workers", "cellSize", "chunkCache", "parallelChunkLoads", "serialEntityTypes",
                "serialBlockEntityTypes")) {
            assertFalse(LiveOptions.names().contains(name), name);
        }
        assertTrue(LiveOptions.isBoolean("parallelTracking"));
        assertFalse(LiveOptions.isBoolean("isolation"));
    }

    @Test
    void parsesValuesAndRestoresInvalidOnes() {
        VanadiumConfig config = new VanadiumConfig();
        assertNull(LiveOptions.set(config, "parallelTracking", "off"));
        assertFalse(config.parallelTracking);
        assertNull(LiveOptions.set(config, "parallelTracking", "TRUE"));
        assertTrue(config.parallelTracking);
        assertNull(LiveOptions.set(config, "isolation", "4"));
        assertEquals(4, config.isolation);

        assertNotNull(LiveOptions.set(config, "parallelTracking", "maybe"));
        assertTrue(config.parallelTracking);
        // Rejected by validate.
        assertNotNull(LiveOptions.set(config, "isolation", "0"));
        assertEquals(4, config.isolation);
        assertNotNull(LiveOptions.set(config, "isolation", "four"));
        assertNotNull(LiveOptions.set(config, "workers", "8"));
        assertEquals(0, config.workers);
    }

    @Test
    void idleWorkersTakesOneOfItsModes() {
        VanadiumConfig config = new VanadiumConfig();
        assertTrue(LiveOptions.names().contains("idleWorkers"));
        assertEquals(List.of("balanced", "hot", "lean"), LiveOptions.choices("idleWorkers"));
        assertNull(LiveOptions.set(config, "idleWorkers", "HOT"));
        assertEquals("hot", config.idleWorkers);
        assertNotNull(LiveOptions.set(config, "idleWorkers", "warm"));
        assertEquals("hot", config.idleWorkers);
        assertNull(LiveOptions.choices("parallelTracking"));
    }

    @Test
    void optionNamesKeepTheirOrder() {
        assertEquals(List.of("enabled", "isolation", "parallelEntities", "skipFailedEntityTicks",
                "parallelBlockEntities", "parallelChunkTicks", "parallelScheduledTicks", "parallelSpawning",
                "parallelTracking", "parallelChunkPackets", "batchPackets", "leanEntityUpdates", "inputOnArrival",
                "crowdedSectionIndex", "fastPaths", "asyncLocate", "asyncPortals", "asyncPlayerIo", "carryOver",
                "idleWorkers", "slowWaveMillis", "detailedTickDiagnostics"), List.copyOf(LiveOptions.names()));
    }

    @Test
    void onlyListedTextFieldsAreLive() {
        // A new text field without accepted values stays out instead of registering and failing on set.
        List<Option> options = Option.of(Fields.class);
        assertEquals(List.of("flag", "count", "mode"),
                List.copyOf(LiveOptions.live(options, Set.of("mode")).keySet()));
        assertEquals(List.of("flag", "count"), List.copyOf(LiveOptions.live(options, Set.of()).keySet()));
    }
}
