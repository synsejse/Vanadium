package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What v3's hub benchmark is compared with has to run the same. */
final class HubBaselineTest {
    private static LiveLaunch baseline(ModBuild build, Map<String, String> properties) {
        return LiveLaunch.resolve(build, LiveFixture.hubBaseline(build), properties::get);
    }

    @Test
    void eachBuildHasItsOwnBesideItsFixtures() {
        assertEquals(LiveFixture.HUB_BENCH_V2, LiveFixture.hubBaseline(ModBuild.V2));
        assertEquals(LiveFixture.HUB_BENCH_FABRIC, LiveFixture.hubBaseline(ModBuild.V3));
        assertEquals("runHubBenchV2", LiveFixture.HUB_BENCH_V2.runTask());
        assertEquals("runHubBenchFabric", LiveFixture.HUB_BENCH_FABRIC.runTask());
        assertEquals("hub-bench-v2", LiveFixture.HUB_BENCH_V2.modName());
        assertEquals("hub-bench-fabric", LiveFixture.HUB_BENCH_FABRIC.modName());

        for (ModBuild build : ModBuild.values()) {
            LiveFixture baseline = LiveFixture.hubBaseline(build);
            assertFalse(LiveFixture.of(build).contains(baseline));
            assertEquals("benchmark", baseline.group());
        }
    }

    @Test
    void theyDifferFromTheUnstalledControlOnlyInTheirNames() {
        for (Map<String, String> workload : List.of(Map.<String, String>of(),
                Map.of("hub.players", "16", "hub.mobs", "2048", "hub.explore", "false", "hub.heap", "6g",
                        "hub.warmupSeconds", "20", "hub.seconds", "60", "live.jfr", "true"),
                Map.of("hub.players", "16", "hub.explorers", "4", "hub.survival", "true"))) {
            Map<String, String> control = new HashMap<>(workload);
            control.put("hub.stallMillis", "0");
            LiveLaunch v3 = LiveLaunch.resolve(ModBuild.V3, LiveFixture.HUB_BENCH, control::get);

            for (ModBuild build : ModBuild.values()) {
                LiveLaunch baseline = baseline(build, workload);
                assertEquals(baseline, baseline(build, control));
                assertEquals(v3.settings(), baseline.settings());
                assertEquals(v3.jfr(), baseline.jfr());

                Map<String, String> expected = new HashMap<>(v3.systemProperties());
                expected.put("vanadium.live.mode", baseline.mode());
                assertEquals(expected, baseline.systemProperties());
            }
        }
    }

    @Test
    void theyRefuseStalls() {
        for (ModBuild build : ModBuild.values()) {
            for (String millis : List.of("1", "100", "5000", "-1", "none")) {
                assertThrows(IllegalArgumentException.class,
                        () -> baseline(build, Map.of("hub.stallMillis", millis)), millis);
            }
        }
    }

    @Test
    void theyRefuseV3sWorkers() {
        for (ModBuild build : ModBuild.values()) {
            for (Map<String, String> workers : List.of(Map.of("hub.workers", "36"),
                    Map.of("hub.backgroundWorkers", "4"),
                    Map.of("hub.workers", "36", "hub.backgroundWorkers", "4"), Map.of("hub.workers", "many"))) {
                assertThrows(IllegalArgumentException.class, () -> baseline(build, workers), workers.toString());
            }
        }
    }

    @Test
    void theyRefuseV3sPlacement() {
        for (ModBuild build : ModBuild.values()) {
            for (String placement : List.of("true", "", "yes")) {
                assertThrows(IllegalArgumentException.class,
                        () -> baseline(build, Map.of("hub.placement", placement)), placement);
            }
            assertEquals(baseline(build, Map.of()), baseline(build, Map.of("hub.placement", "false")));
        }
    }

    @Test
    void neitherHasSettingsForItsMods() {
        for (ModBuild build : ModBuild.values()) {
            ServerSettings settings = baseline(build, Map.of()).settings().serverSettings();
            assertEquals(Map.of(), settings.vanadium());
            assertNull(settings.c2meParallelism());
        }
    }
}
