package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class HubBenchSettingsTest {
    @TempDir
    private Path run;

    private static LiveLaunch launch(Map<String, String> properties) {
        return LiveLaunch.resolve(ModBuild.V3, LiveFixture.HUB_BENCH, properties::get);
    }

    @Test
    void theFixtureGetsEveryDefaultButTheHeap() {
        Map<String, String> expected = new HashMap<>();
        expected.put("vanadium.live.mode", "hubBench");
        expected.put("vanadium.live.jfr", "false");
        expected.put("vanadium.hub.players", "4");
        expected.put("vanadium.hub.mobs", "256");
        expected.put("vanadium.hub.warmupSeconds", "15");
        expected.put("vanadium.hub.seconds", "30");
        expected.put("vanadium.hub.stallMillis", "100");
        expected.put("vanadium.hub.stallEveryMillis", "1000");
        expected.put("vanadium.hub.explore", "true");
        expected.put("vanadium.hub.explorers", "1");
        expected.put("vanadium.hub.survival", "false");
        assertEquals(expected, launch(Map.of()).systemProperties());

        FixtureSettings settings = launch(Map.of()).settings();
        assertEquals(List.of("-Xms3g", "-Xmx3g", "-XX:+UseZGC"), settings.jvmArgs());
        assertEquals("4", settings.serverSettings().serverProperties().get("max-players"));
        assertEquals(12, settings.timeoutMinutes());
    }

    @Test
    void setValuesReachTheFixtureAndTheJvm() {
        LiveLaunch launch = launch(Map.of("hub.stallMillis", "0", "hub.explore", "false", "hub.heap", "6144m",
                "live.jfr", "true"));
        assertTrue(launch.jfr());
        assertEquals("0", launch.systemProperties().get("vanadium.hub.stallMillis"));
        assertEquals("false", launch.systemProperties().get("vanadium.hub.explore"));
        assertEquals(List.of("-Xms6144m", "-Xmx6144m", "-XX:+UseZGC"), launch.settings().jvmArgs());
    }

    @Test
    void theLongestRunHasTwiceItsTimeBesidesTheSetup() {
        assertEquals(80, launch(Map.of("hub.warmupSeconds", "300", "hub.seconds", "1800")).settings().timeoutMinutes());
    }

    @Test
    void limitsAreAcceptedAndWhatIsBeyondThemIsRefused() {
        Map<String, List<String>> limits = Map.of("hub.players", List.of("2", "128"),
                "hub.mobs", List.of("4", "20000"), "hub.warmupSeconds", List.of("1", "300"),
                "hub.seconds", List.of("3", "1800"), "hub.stallMillis", List.of("0", "5000"),
                "hub.stallEveryMillis", List.of("100", "60000"));
        limits.forEach((name, range) -> {
            int min = Integer.parseInt(range.getFirst());
            int max = Integer.parseInt(range.getLast());
            launch(Map.of(name, String.valueOf(min)));
            launch(Map.of(name, String.valueOf(max)));
            for (String value : List.of(String.valueOf(min - 1), String.valueOf(max + 1), "many")) {
                assertThrows(IllegalArgumentException.class, () -> launch(Map.of(name, value)), name + "=" + value);
            }
        });
        assertThrows(IllegalArgumentException.class, () -> launch(Map.of("hub.explore", "yes")));
        assertThrows(IllegalArgumentException.class, () -> launch(Map.of("hub.heap", "512m")));
        assertThrows(IllegalArgumentException.class, () -> launch(Map.of("live.jfr", "1")));
    }

    @Test
    void explorersAndTheVisitorLeaveSomeoneInTheHub() {
        for (int explorers = 1; explorers <= 4; explorers++) {
            for (boolean survival : new boolean[]{false, true}) {
                int fewest = explorers + (survival ? 2 : 1);
                Map<String, String> properties = new HashMap<>(Map.of("hub.explorers", String.valueOf(explorers),
                        "hub.survival", String.valueOf(survival), "hub.players", String.valueOf(fewest)));
                LiveLaunch launch = launch(properties);
                assertEquals(String.valueOf(explorers), launch.systemProperties().get("vanadium.hub.explorers"));
                assertEquals(String.valueOf(survival), launch.systemProperties().get("vanadium.hub.survival"));
                assertEquals(String.valueOf(fewest),
                        launch.settings().serverSettings().serverProperties().get("max-players"));

                properties.put("hub.players", String.valueOf(fewest - 1));
                assertThrows(IllegalArgumentException.class, () -> launch(properties), properties.toString());
            }
        }
        launch(Map.of("hub.players", "2", "hub.explore", "false", "hub.survival", "true"));
    }

    @Test
    void refusesExplorersAndSurvivalThatCannotRun() {
        for (String explorers : List.of("0", "5", "many")) {
            assertThrows(IllegalArgumentException.class,
                    () -> launch(Map.of("hub.players", "16", "hub.explorers", explorers)), explorers);
        }
        assertThrows(IllegalArgumentException.class,
                () -> launch(Map.of("hub.players", "16", "hub.explorers", "2", "hub.explore", "false")));
        assertThrows(IllegalArgumentException.class, () -> launch(Map.of("hub.survival", "yes")));
        assertThrows(IllegalArgumentException.class,
                () -> launch(Map.of("hub.survival", "true", "hub.seconds", "29")));
        launch(Map.of("hub.survival", "true", "hub.seconds", "30"));
    }

    @Test
    void workersReachV3UnderItsOwnNames() {
        Map<String, String> expected = new HashMap<>(launch(Map.of()).systemProperties());
        expected.put("vanadium.workers", "72");
        assertEquals(expected, launch(Map.of("hub.workers", "72")).systemProperties());

        expected.put("vanadium.backgroundWorkers", "12");
        assertEquals(expected, launch(Map.of("hub.workers", "72", "hub.backgroundWorkers", "12")).systemProperties());

        launch(Map.of("hub.workers", "2", "hub.backgroundWorkers", "1"));
        launch(Map.of("hub.workers", "1024", "hub.backgroundWorkers", "1023"));
    }

    @Test
    void refusesWorkersThatCannotRun() {
        for (String workers : List.of("1", "0", "-1", "1025", "", "many")) {
            assertThrows(IllegalArgumentException.class, () -> launch(Map.of("hub.workers", workers)), workers);
        }
        for (String background : List.of("0", "-1", "36", "37", "", "few")) {
            assertThrows(IllegalArgumentException.class,
                    () -> launch(Map.of("hub.workers", "36", "hub.backgroundWorkers", background)), background);
        }
        assertThrows(IllegalArgumentException.class, () -> launch(Map.of("hub.backgroundWorkers", "4")),
                "the build doesn't know how many workers there are");
    }

    @Test
    void placementReachesV3UnderItsOwnNameWithNativeAccess() {
        LiveLaunch placed = launch(Map.of("hub.placement", "true"));
        Map<String, String> expected = new HashMap<>(launch(Map.of()).systemProperties());
        expected.put("vanadium.placement", "true");
        assertEquals(expected, placed.systemProperties());
        assertEquals(List.of("-Xms3g", "-Xmx3g", "-XX:+UseZGC", "--enable-native-access=ALL-UNNAMED"),
                placed.settings().jvmArgs());

        assertEquals(launch(Map.of()), launch(Map.of("hub.placement", "false")));
    }

    @Test
    void refusesPlacementThatIsNeitherOnNorOff() {
        for (String placement : List.of("", "TRUE", "1", "yes", " true")) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> launch(Map.of("hub.placement", placement)), placement);
            assertEquals("hub.placement must be true or false, not '" + placement + "'", refused.getMessage());
        }
    }

    @Test
    void aRunWithoutItsResultFails() throws IOException {
        Files.createDirectories(this.run.resolve("logs"));
        Files.writeString(this.run.resolve("logs/latest.log"), "[Server thread/INFO]: done\n");
        Files.writeString(this.run.resolve("vanadium-live-passed.txt"), "hubBench");
        LiveLaunch launch = launch(Map.of());
        assertThrows(IllegalStateException.class, () -> launch.verify(this.run));
        Files.createFile(this.run.resolve("hub.json"));
        assertThrows(IllegalStateException.class, () -> launch.verify(this.run));

        Files.writeString(this.run.resolve("hub.json"), "{}\n");
        launch.verify(this.run);
    }
}
