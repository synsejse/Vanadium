package com.synsenetwork.vanadium.gradle;

import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LiveLaunchTest {
    @TempDir
    private Path directory;

    private static LiveLaunch launch(LiveFixture fixture, Map<String, String> properties) {
        return LiveLaunch.resolve(ModBuild.V2, fixture, properties::get);
    }

    @Test
    void theServerGetsEveryPropertyOfItsFixture() {
        LiveLaunch launch = launch(LiveFixture.INTEGRATION, Map.of("live.ticks", "800", "mixed.players", "3"));
        assertEquals(Map.of("vanadium.live.mode", "integration", "vanadium.live.jfr", "false",
                "vanadium.live.ticks", "800", "vanadium.live.sprint", "true"), launch.systemProperties());
        assertFalse(launch.jfr());
        assertTrue(launch(LiveFixture.INTEGRATION, Map.of("live.jfr", "true")).jfr());
    }

    @Test
    void featureBenchExpectsSamplesForEveryRoundAndOptionalRecordings() {
        FixtureSettings settings = launch(LiveFixture.FEATURE_BENCH, Map.of("bench.rounds", "2")).settings();
        assertEquals(Map.of("vanadium/results/feature-bench-*.json", 1L, "feature-bench/samples.csv", 5L,
                "feature-bench/*-off.jfr", 1L, "feature-bench/*-on.jfr", 1L), settings.outputs());
        assertEquals(Set.of("vanadium/results/feature-bench-*.json", "feature-bench/samples.csv"),
                launch(LiveFixture.FEATURE_BENCH, Map.of("bench.jfr", "false")).settings().outputs().keySet());
        // It would record the timing samples.
        assertThrows(IllegalArgumentException.class,
                () -> launch(LiveFixture.FEATURE_BENCH, Map.of("live.jfr", "true")));
    }

    @Test
    void malformedBenchmarkPropertiesFailOnlyTheirOwnFixture() {
        Map<String, String> malformed = Map.of("mixed.window", "0", "crowd.window", "0", "bench.rounds", "-1");
        assertThrows(IllegalArgumentException.class, () -> launch(LiveFixture.MIXED_BENCH, malformed));
        assertThrows(IllegalArgumentException.class, () -> launch(LiveFixture.CROWD_BENCH, malformed));
        assertThrows(IllegalArgumentException.class, () -> launch(LiveFixture.FEATURE_BENCH, malformed));
        assertEquals(launch(LiveFixture.INTEGRATION, Map.of()), launch(LiveFixture.INTEGRATION, malformed));
    }

    @Test
    void verifierRequiresEveryExpectedOutput() throws IOException {
        Path run = this.runDirectory("logs", "mixed-bench", "results");
        Files.writeString(run.resolve("logs/latest.log"), "[Server thread/INFO]: done\n");
        Files.writeString(run.resolve("vanadium-live-passed.txt"), "mixedBench");
        Map<String, Long> outputs =
                Map.of("mixed-bench/windows.csv", 3L, "results/mixed-bench-*.json", 1L, "gc.log", 1L);
        LiveLaunch launch = finished("mixedBench", false, outputs, List.of());
        assertThrows(IllegalStateException.class, () -> launch.verify(run));

        Files.writeString(run.resolve("mixed-bench/windows.csv"), "header\n0\n");
        Files.writeString(run.resolve("results/mixed-bench-2026.json"), "{}\n");
        Files.writeString(run.resolve("gc.log"), "[0.001s] gc\n");
        // One window row short.
        assertThrows(IllegalStateException.class, () -> launch.verify(run));
        Files.writeString(run.resolve("mixed-bench/windows.csv"), "1\n", StandardOpenOption.APPEND);
        launch.verify(run);
        Files.delete(run.resolve("gc.log"));
        assertThrows(IllegalStateException.class, () -> launch.verify(run));
        Files.writeString(run.resolve("gc.log"), "[0.001s] gc\n");

        // An empty recording is not a recording.
        LiveLaunch recorded = finished("mixedBench", true, outputs, List.of());
        Files.createFile(run.resolve("live.jfr"));
        assertThrows(IllegalStateException.class, () -> recorded.verify(run));
        // A pass marker from another fixture does not count.
        LiveLaunch other = finished("integration", false, outputs, List.of());
        assertThrows(IllegalStateException.class, () -> other.verify(run));
        // Nor does a run with the default of an option that was mistyped.
        Files.writeString(run.resolve("logs/latest.log"),
                "[main/WARN]: Config option 'isolaton' in vanadium.toml is unknown and is ignored\n",
                StandardOpenOption.APPEND);
        assertThrows(IllegalStateException.class, () -> launch.verify(run));
    }

    /** With what counts once the run is over. */
    private static LiveLaunch finished(String mode, boolean jfr, Map<String, Long> outputs,
                                       List<String> expectedErrors) {
        return new LiveLaunch(mode, jfr, Map.of(),
                new FixtureSettings(10, List.of(), ServerSettings.small(Map.of()), outputs, expectedErrors));
    }

    private Path runDirectory(String... children) throws IOException {
        Path run = this.directory.resolve("run");
        for (String child : children) {
            Files.createDirectories(run.resolve(child));
        }
        return run;
    }

    @Test
    void verifierWantsTheProvokedErrorsAndNoOthers() throws IOException {
        Path run = this.runDirectory("logs");
        Files.writeString(run.resolve("vanadium-live-passed.txt"), "integration");
        Path log = run.resolve("logs/latest.log");
        LiveLaunch launch =
                finished("integration", false, Map.of(), List.of("leads nowhere", "no place to respawn"));
        Files.writeString(log, "[Server thread/ERROR]: A portal leads nowhere\n"
                + "[Server thread/ERROR]: There is no place to respawn\n");
        launch.verify(run);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> finished("integration", false, Map.of(), List.of("leads nowhere")).verify(run));
        assertTrue(failure.getMessage().contains("There is no place to respawn"));
        Files.writeString(log, "[Server thread/ERROR]: A portal leads nowhere\n");
        assertThrows(IllegalStateException.class, () -> launch.verify(run));
    }

    @Test
    void featureBenchVerifierAcceptsTheFixtureFileNames() throws IOException {
        Path run = this.runDirectory("logs", "feature-bench", "vanadium/results");
        Files.writeString(run.resolve("logs/latest.log"), "[Server thread/INFO]: FEATURE_BENCH_PASSED\n");
        Files.writeString(run.resolve("vanadium-live-passed.txt"), "featureBench");
        Files.writeString(run.resolve("vanadium/results/feature-bench-2026.json"), "{}\n");
        // An unmatched filter leaves the header alone.
        Path samples = run.resolve("feature-bench/samples.csv");
        Files.writeString(samples,
                "case,enabled,round,operations,wall_ns,caller_cpu_ns,worker_cpu_ns,allocated_bytes\n");
        LiveLaunch launch = launch(LiveFixture.FEATURE_BENCH, Map.of("bench.rounds", "1"));
        assertThrows(IllegalStateException.class, () -> launch.verify(run));

        Files.writeString(samples, "spawn-x,false,0,1,1,1,1,1\nspawn-x,true,0,1,1,1,1,1\n", StandardOpenOption.APPEND);
        assertThrows(IllegalStateException.class, () -> launch.verify(run));
        // Recordings aren't text.
        byte[] recording = {1, (byte) 0xff};
        Files.write(run.resolve("feature-bench/spawn-x-off.jfr"), recording);
        assertThrows(IllegalStateException.class, () -> launch.verify(run));
        Files.write(run.resolve("feature-bench/spawn-x-on.jfr"), recording);
        launch.verify(run);
        launch(LiveFixture.FEATURE_BENCH, Map.of("bench.rounds", "1", "bench.jfr", "false")).verify(run);
    }

    @Test
    void liveRunWritesFixtureSettingsOverTheIsolatedDefaultsAndRefusesReuse() throws IOException {
        Path run = this.directory.resolve("run");
        Task task = this.task();
        PrepareLiveRun prepare = this.prepare(run, task.getProject(),
                launch(LiveFixture.MIXED_BENCH, Map.of("mixed.mode", "serial")));
        prepare.execute(task);

        List<String> properties = Files.readAllLines(run.resolve("server.properties"));
        assertTrue(properties.contains("level-type=minecraft:normal"));
        assertTrue(properties.contains("max-tick-time=300000"));
        assertTrue(properties.contains("server-ip=127.0.0.1"));
        assertEquals(1, properties.stream().filter(line -> line.startsWith("level-type=")).count());
        assertEquals("enabled = false\nworkers = 0\nisolation = 2\n",
                Files.readString(run.resolve("config/vanadium.toml")));
        assertFalse(Files.exists(run.resolve("config/c2me.toml")));
        assertTrue(Files.isRegularFile(run.resolve("mods/fixture.jar")));
        assertThrows(IllegalStateException.class, () -> prepare.execute(task));
    }

    @Test
    void v3RunsOnlyItsOwnSuiteWithoutSettingsForTheModsOfV2() throws IOException {
        assertEquals(List.of(LiveFixture.INTEGRATION, LiveFixture.HUB_BENCH, LiveFixture.TERRAIN,
                LiveFixture.SAVE_FAILURES, LiveFixture.ROUND_TRIP), LiveFixture.of(ModBuild.V3));
        assertEquals(List.of(LiveFixture.INTEGRATION, LiveFixture.FEATURE_BENCH, LiveFixture.MIXED_BENCH,
                LiveFixture.CROWD_BENCH), LiveFixture.of(ModBuild.V2));
        LiveLaunch launch = LiveLaunch.resolve(ModBuild.V3, LiveFixture.INTEGRATION, Map.of("live.jfr", "true")::get);
        assertEquals(15, launch.settings().timeoutMinutes());
        assertEquals(Map.of("vanadium.live.mode", "integration", "vanadium.live.jfr", "true"),
                launch.systemProperties());
        String player = "fba48dc1-dfde-373e-b13f-68043fb71fc0";
        assertEquals(List.of(player + ".dat could ", player + ".json could ",
                "Returning can't join near chunk [-400, -401] in minecraft:overworld",
                "can't respawn, because the chunks there can't be loaded",
                "Endfarer can't leave through the End portal at",
                "can't leave through the End gateway at",
                "level.dat could not be written. Its content is kept in memory until the next save",
                "Could not save data to scoreboard.dat",
                "The flushed save could not write everything to the disk: the data of the server",
                "The flushed save could not write everything to the disk: the chunks of minecraft:overworld"),
                launch.settings().expectedErrors());

        Path run = this.directory.resolve("run");
        Task task = this.task();
        this.prepare(run, task.getProject(), launch).execute(task);
        List<String> properties = Files.readAllLines(run.resolve("server.properties"));
        assertTrue(properties.containsAll(List.of("server-ip=127.0.0.1", "online-mode=false",
                "white-list=false", "max-players=4")));
        assertFalse(Files.exists(run.resolve("config/vanadium.toml")));
        assertFalse(Files.exists(run.resolve("config/c2me.toml")));
    }

    @Test
    void v3sOptInFixturesHaveTheirOwnTasksAndMods() {
        assertEquals("runHubBench", LiveFixture.HUB_BENCH.runTask());
        assertEquals("hubbench", LiveFixture.HUB_BENCH.packageDirectory());
        assertEquals("hub-bench", LiveFixture.HUB_BENCH.modName());
        assertEquals("benchmark", LiveFixture.HUB_BENCH.group());

        assertEquals("runTerrain", LiveFixture.TERRAIN.runTask());
        assertEquals("terrain", LiveFixture.TERRAIN.packageDirectory());
        assertEquals("terrain", LiveFixture.TERRAIN.modName());
        assertEquals("verification", LiveFixture.TERRAIN.group());

        assertEquals("runSaveFailures", LiveFixture.SAVE_FAILURES.runTask());
        assertEquals("saveFailuresJar", LiveFixture.SAVE_FAILURES.jarTask());
        assertEquals("savefailures", LiveFixture.SAVE_FAILURES.packageDirectory());
        assertEquals("save-failures", LiveFixture.SAVE_FAILURES.modName());
        assertEquals("verification", LiveFixture.SAVE_FAILURES.group());

        // runRoundTrip is the whole trip, of which this is the part on v3.
        assertEquals("runRoundTripV3", LiveFixture.ROUND_TRIP.runTask());
        assertEquals("roundTripV3Jar", LiveFixture.ROUND_TRIP.jarTask());
        assertEquals("roundtrip", LiveFixture.ROUND_TRIP.packageDirectory());
        assertEquals("round-trip", LiveFixture.ROUND_TRIP.modName());
        assertEquals("verification", LiveFixture.ROUND_TRIP.group());
    }

    @Test
    void hubBenchRunsOnTheFlatWorldWithoutSettingsForTheModsOfV2() throws IOException {
        Path run = this.directory.resolve("run");
        Task task = this.task();
        LiveLaunch launch = LiveLaunch.resolve(ModBuild.V3, LiveFixture.HUB_BENCH, Map.of("hub.players", "9")::get);
        this.prepare(run, task.getProject(), launch).execute(task);

        List<String> properties = Files.readAllLines(run.resolve("server.properties"));
        assertTrue(properties.containsAll(List.of("server-ip=127.0.0.1", "level-seed=12345",
                "level-type=minecraft:flat", "online-mode=false", "max-players=9", "view-distance=6",
                "simulation-distance=4")));
        assertFalse(Files.exists(run.resolve("config/vanadium.toml")));
        assertFalse(Files.exists(run.resolve("config/c2me.toml")));
    }

    @Test
    void terrainRunsOnVanillasNoiseWithAFixedSeed() throws IOException {
        // A malformed property of another fixture is none of its business.
        LiveLaunch launch = LiveLaunch.resolve(ModBuild.V3, LiveFixture.TERRAIN,
                Map.of("live.jfr", "true", "hub.players", "none")::get);
        assertTrue(launch.jfr());
        assertEquals(Map.of("vanadium.live.mode", "terrain", "vanadium.live.jfr", "true",
                "vanadium.terrain.order", "off"), launch.systemProperties());
        assertEquals(List.of("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), launch.settings().jvmArgs());
        assertEquals(10, launch.settings().timeoutMinutes());
        assertEquals(Map.of(), launch.settings().outputs());

        Path run = this.directory.resolve("run");
        Task task = this.task();
        this.prepare(run, task.getProject(), launch).execute(task);
        List<String> properties = Files.readAllLines(run.resolve("server.properties"));
        assertTrue(properties.containsAll(List.of("server-ip=127.0.0.1", "level-seed=12345",
                "level-type=minecraft:normal")));
        assertFalse(Files.exists(run.resolve("config/vanadium.toml")));
        assertFalse(Files.exists(run.resolve("config/c2me.toml")));
    }

    @Test
    void theRoundTripLetsOnePlayerIntoAnOrdinaryWorld() throws IOException {
        LiveLaunch launch = LiveLaunch.resolve(ModBuild.V3, LiveFixture.ROUND_TRIP, Map.<String, String>of()::get);
        assertEquals(Map.of("vanadium.live.mode", "roundTripV3", "vanadium.live.jfr", "false"),
                launch.systemProperties());
        assertEquals(List.of("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), launch.settings().jvmArgs());
        assertEquals(List.of(), launch.settings().expectedErrors());

        Path run = this.directory.resolve("run");
        Task task = this.task();
        this.prepare(run, task.getProject(), launch).execute(task);
        assertTrue(Files.readAllLines(run.resolve("server.properties")).containsAll(List.of("server-ip=127.0.0.1",
                "level-type=minecraft:normal", "online-mode=false", "white-list=false", "max-players=1")));
        assertFalse(Files.exists(run.resolve("config/vanadium.toml")));
    }

    @Test
    void terrainInAnOrderLeavesACaptureOfTheSameWorld() {
        LiveLaunch usual = LiveLaunch.resolve(ModBuild.V3, LiveFixture.TERRAIN, Map.<String, String>of()::get);
        for (String order : List.of("forward", "reversed")) {
            LiveLaunch launch =
                    LiveLaunch.resolve(ModBuild.V3, LiveFixture.TERRAIN, Map.of("terrain.order", order)::get);
            assertEquals("terrain", launch.mode());
            assertEquals(order, launch.systemProperties().get("vanadium.terrain.order"));
            assertEquals(Map.of("terrain-order.tsv", 9_216L), launch.settings().outputs());
            assertEquals(usual.settings().serverSettings(), launch.settings().serverSettings());
        }
        assertThrows(IllegalArgumentException.class, () ->
                LiveLaunch.resolve(ModBuild.V3, LiveFixture.TERRAIN, Map.of("terrain.order", "backwards")::get));
    }

    @Test
    void saveFailuresWantsEachOfItsErrorsAndNoOther() throws IOException {
        LiveLaunch launch = LiveLaunch.resolve(ModBuild.V3, LiveFixture.SAVE_FAILURES, Map.of("live.jfr", "true")::get);
        assertTrue(launch.jfr());
        assertEquals(Map.of("vanadium.live.mode", "saveFailures", "vanadium.live.jfr", "true"),
                launch.systemProperties());

        Path run = this.runDirectory("logs");
        Files.writeString(run.resolve("vanadium-live-passed.txt"), "saveFailures");
        Files.write(run.resolve("live.jfr"), new byte[] {1});
        Path log = run.resolve("logs/latest.log");
        List<String> lines = launch.settings().expectedErrors().stream()
                .map(error -> "[12:00:00] [Server thread/ERROR] (Vanadium) " + error).toList();
        Files.write(log, lines);
        launch.verify(run);

        for (String line : lines) {
            Files.write(log, lines.stream().filter(other -> !other.equals(line)).toList());
            assertThrows(IllegalStateException.class, () -> launch.verify(run), line);
        }
        // The same failures of another chunk or level are not the provoked ones.
        for (String unexpected : List.of("Failed to save chunk -150,301",
                "Not everything could be saved: the chunks of minecraft:the_nether")) {
            Files.write(log, lines);
            Files.writeString(log, "[12:00:00] [Server thread/ERROR] (Minecraft) " + unexpected + "\n",
                    StandardOpenOption.APPEND);
            assertThrows(IllegalStateException.class, () -> launch.verify(run), unexpected);
        }
    }

    private Task task() {
        Project project = ProjectBuilder.builder().withProjectDir(this.directory.toFile()).build();
        return project.getTasks().register("live").get();
    }

    private PrepareLiveRun prepare(Path run, Project project, LiveLaunch launch) throws IOException {
        Path eula = Files.writeString(this.directory.resolve("eula.txt"), "eula=true\n");
        Path jar = Files.writeString(this.directory.resolve("fixture.jar"), "jar");
        return new PrepareLiveRun(run.toFile(), false, eula.toFile(), List.of(), jar.toFile(),
                project.provider(() -> launch.settings().serverSettings()));
    }

    @Test
    void smallFixturesRunOnTheFlatWorldWithFourWorkers() throws IOException {
        Task task = this.task();
        Map<LiveFixture, String> maxTickTimes =
                Map.of(LiveFixture.INTEGRATION, "60000", LiveFixture.FEATURE_BENCH, "-1");
        for (LiveFixture fixture : maxTickTimes.keySet()) {
            Path run = this.directory.resolve(fixture.runName());
            this.prepare(run, task.getProject(), launch(fixture, Map.of())).execute(task);

            List<String> properties = Files.readAllLines(run.resolve("server.properties"));
            assertTrue(properties.contains("level-type=minecraft:flat"));
            assertTrue(properties.contains("view-distance=4"));
            assertEquals(List.of("max-tick-time=" + maxTickTimes.get(fixture)),
                    properties.stream().filter(line -> line.startsWith("max-tick-time=")).toList());
            assertEquals("workers = 4\nisolation = 2\n", Files.readString(run.resolve("config/vanadium.toml")));
            assertEquals("version = 3\nglobalExecutorParallelism = 4\n",
                    Files.readString(run.resolve("config/c2me.toml")));
        }
    }
}
