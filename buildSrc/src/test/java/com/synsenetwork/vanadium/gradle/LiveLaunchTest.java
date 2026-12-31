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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LiveLaunchTest {
    private static final LiveSettings SETTINGS = LiveSettings.small(Map.of());

    @TempDir
    private Path directory;

    private static LiveLaunch launch(LiveFixture fixture, Map<String, String> properties) {
        return LiveLaunch.resolve(fixture, properties::get);
    }

    @Test
    void integrationKeepsItsLaunchValues() {
        LiveLaunch launch = launch(LiveFixture.INTEGRATION, Map.of("live.ticks", "800"));
        assertEquals(Map.of("vanadium.live.mode", "integration", "vanadium.live.jfr", "false",
                "vanadium.live.ticks", "800", "vanadium.live.sprint", "true"), launch.systemProperties());
        assertEquals(List.of("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), launch.jvmArgs());
        assertEquals(LiveSettings.small(Map.of("online-mode", "false", "white-list", "false", "max-players", "5")),
                launch.settings());
        assertEquals(5, launch.timeoutMinutes());
        assertTrue(launch.outputs().isEmpty());
        assertFalse(launch.jfr());
        assertTrue(launch(LiveFixture.INTEGRATION, Map.of("live.jfr", "true")).jfr());
    }

    @Test
    void benchmarkLaunchesCarryTheirSettings() {
        LiveLaunch mixed = launch(LiveFixture.MIXED_BENCH, Map.of("mixed.mode", "serial", "live.jfr", "true"));
        MixedBenchSettings settings = new MixedBenchSettings(Map.of("mixed.mode", "serial")::get);
        Map<String, String> expected = new HashMap<>(settings.systemProperties());
        expected.put("vanadium.live.mode", "mixedBench");
        expected.put("vanadium.live.jfr", "true");
        assertEquals(expected, mixed.systemProperties());
        assertEquals(settings.jvmArgs(), mixed.jvmArgs());
        assertEquals(settings.liveSettings(), mixed.settings());
        assertEquals(settings.expectedOutputs(), mixed.outputs());
        assertEquals(settings.timeoutMinutes(), mixed.timeoutMinutes());
        assertEquals(15, launch(LiveFixture.MIXED_BENCH,
                Map.of("mixed.warmup", "0", "mixed.window", "20", "mixed.windows", "1")).timeoutMinutes());

        Map<String, String> warmup = Map.of("cold.arm", "warmup", "cold.classLog", "true");
        LiveLaunch cold = launch(LiveFixture.COLD_EXPLOSION, warmup);
        ColdExplosionSettings coldSettings = new ColdExplosionSettings(warmup::get);
        assertEquals(coldSettings.jvmArgs(), cold.jvmArgs());
        assertEquals("warmup", cold.systemProperties().get("vanadium.cold.arm"));
        assertEquals(coldSettings.expectedOutputs(), cold.outputs());
        assertEquals(10, cold.timeoutMinutes());
    }

    @Test
    void featureBenchExpectsSamplesForEveryRoundAndOptionalRecordings() {
        LiveLaunch launch = launch(LiveFixture.FEATURE_BENCH,
                Map.of("bench.filter", "spawn-.*", "bench.rounds", "2", "bench.scale", "0.1"));
        assertEquals(Map.of("vanadium.live.mode", "featureBench", "vanadium.live.jfr", "false",
                "vanadium.bench.workers", "4", "vanadium.bench.rounds", "2", "vanadium.bench.scale", "0.1",
                "vanadium.bench.filter", "spawn-.*", "vanadium.bench.jfr", "true"), launch.systemProperties());
        assertEquals(List.of("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), launch.jvmArgs());
        assertEquals(20, launch.timeoutMinutes());
        assertEquals("-1", launch.settings().serverProperties().get("max-tick-time"));
        assertEquals(SETTINGS.vanadium(), launch.settings().vanadium());
        assertEquals(Map.of("vanadium/results/feature-bench-*.json", 1L, "feature-bench/samples.csv", 5L,
                "feature-bench/*-off.jfr", 1L, "feature-bench/*-on.jfr", 1L), launch.outputs());
        assertEquals(Set.of("vanadium/results/feature-bench-*.json", "feature-bench/samples.csv"),
                launch(LiveFixture.FEATURE_BENCH, Map.of("bench.jfr", "false")).outputs().keySet());
        assertEquals(25L, launch(LiveFixture.FEATURE_BENCH, Map.of()).outputs().get("feature-bench/samples.csv"));
        assertThrows(IllegalArgumentException.class,
                () -> launch(LiveFixture.FEATURE_BENCH, Map.of("bench.rounds", "two")));
        assertThrows(IllegalArgumentException.class,
                () -> launch(LiveFixture.FEATURE_BENCH, Map.of("bench.jfr", "yes")));
        // It would record the timing samples.
        assertThrows(IllegalArgumentException.class,
                () -> launch(LiveFixture.FEATURE_BENCH, Map.of("live.jfr", "true")));
    }

    @Test
    void malformedBenchmarkPropertiesFailOnlyTheirOwnFixture() {
        Map<String, String> malformed = Map.of("mixed.window", "0", "cold.arm", "tnt", "bench.rounds", "-1");
        assertThrows(IllegalArgumentException.class, () -> launch(LiveFixture.MIXED_BENCH, malformed));
        assertThrows(IllegalArgumentException.class, () -> launch(LiveFixture.COLD_EXPLOSION, malformed));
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
        LiveLaunch launch = new LiveLaunch("mixedBench", 10, false, Map.of(), List.of(), SETTINGS, outputs, List.of());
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
        LiveLaunch recorded =
                new LiveLaunch("mixedBench", 10, true, Map.of(), List.of(), SETTINGS, outputs, List.of());
        Files.createFile(run.resolve("live.jfr"));
        assertThrows(IllegalStateException.class, () -> recorded.verify(run));
        // A pass marker from another fixture does not count.
        LiveLaunch other =
                new LiveLaunch("integration", 10, false, Map.of(), List.of(), SETTINGS, outputs, List.of());
        assertThrows(IllegalStateException.class, () -> other.verify(run));
        // Nor does a run with the default of an option that was mistyped.
        Files.writeString(run.resolve("logs/latest.log"),
                "[main/WARN]: Config option 'isolaton' in vanadium.toml is unknown and is ignored\n",
                StandardOpenOption.APPEND);
        assertThrows(IllegalStateException.class, () -> launch.verify(run));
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
        LiveLaunch launch = provoking(List.of("leads nowhere", "no place to respawn"));
        Files.writeString(log, "[Server thread/ERROR]: A portal leads nowhere\n"
                + "[Server thread/ERROR]: There is no place to respawn\n");
        launch.verify(run);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> provoking(List.of("leads nowhere")).verify(run));
        assertTrue(failure.getMessage().contains("There is no place to respawn"));
        Files.writeString(log, "[Server thread/ERROR]: A portal leads nowhere\n");
        assertThrows(IllegalStateException.class, () -> launch.verify(run));
    }

    private static LiveLaunch provoking(List<String> expectedErrors) {
        return new LiveLaunch("integration", 5, false, Map.of(), List.of(), SETTINGS, Map.of(), expectedErrors);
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
        PrepareLiveRun prepare = this.prepare(run, task.getProject(), LiveFixture.MIXED_BENCH,
                Map.of("mixed.mode", "serial"));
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

    private Task task() {
        Project project = ProjectBuilder.builder().withProjectDir(this.directory.toFile()).build();
        return project.getTasks().register("live").get();
    }

    private PrepareLiveRun prepare(Path run, Project project, LiveFixture fixture, Map<String, String> properties)
            throws IOException {
        Path eula = Files.writeString(this.directory.resolve("eula.txt"), "eula=true\n");
        Path jar = Files.writeString(this.directory.resolve("fixture.jar"), "jar");
        return new PrepareLiveRun(run.toFile(), false, eula.toFile(), List.of(), jar.toFile(),
                project.provider(() -> launch(fixture, properties).settings()));
    }

    @Test
    void otherFixturesKeepTheirPreviousLaunchFiles() throws IOException {
        Task task = this.task();
        Map<LiveFixture, String> maxTickTimes =
                Map.of(LiveFixture.INTEGRATION, "60000", LiveFixture.FEATURE_BENCH, "-1");
        for (LiveFixture fixture : maxTickTimes.keySet()) {
            Path run = this.directory.resolve(fixture.runName());
            this.prepare(run, task.getProject(), fixture, Map.of()).execute(task);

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
