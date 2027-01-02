package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Everything one live fixture launches with and must leave behind, resolved from its {@code -P} properties in one
 * place. The build reads it lazily: Loom resolves run configurations only for a run that executes, so a malformed
 * {@code mixed.*}, {@code crowd.*} or {@code hub.*} value fails that run and never an unrelated task. (The run
 * directory is not part of it: Loom finalises run directories during configuration.)
 *
 * @param mode             the run's name, which its server writes down once everything has passed
 * @param jfr              whether the run is recorded
 * @param systemProperties for the fixture itself, in the server's JVM
 */
public record LiveLaunch(String mode, boolean jfr, Map<String, String> systemProperties, FixtureSettings settings)
        implements Serializable {
    /** @param property gives a {@code -P} property by its name, or null */
    public static LiveLaunch resolve(ModBuild build, LiveFixture fixture,
                                     Function<String, @Nullable String> property) {
        StrictProperties properties = new StrictProperties(property);
        boolean jfr = properties.flag("live.jfr", false);
        FixtureSettings settings = switch (fixture) {
            case INTEGRATION -> switch (build) {
                case V2 -> IntegrationSettings.of(properties);
                case V3 -> IntegrationSettings.ofV3();
            };
            case FEATURE_BENCH -> FeatureBenchSettings.of(properties);
            case MIXED_BENCH -> MixedBenchSettings.of(properties);
            case CROWD_BENCH -> CrowdBenchSettings.of(properties);
            case HUB_BENCH -> HubBenchSettings.of(properties);
            case HUB_BENCH_V2, HUB_BENCH_FABRIC -> HubBenchSettings.ofBaseline(properties);
            case TERRAIN -> TerrainSettings.of(properties);
            case SAVE_FAILURES -> SaveFailuresSettings.of();
            case ROUND_TRIP -> RoundTripSettings.of();
        };

        Map<String, String> systemProperties = new LinkedHashMap<>();
        systemProperties.put("vanadium.live.mode", fixture.runName());
        properties.values().forEach((name, value) -> systemProperties.put("vanadium." + name, value));
        return new LiveLaunch(fixture.runName(), jfr, systemProperties, settings);
    }

    /**
     * Checks a finished run: the pass marker, the JFR recording when requested, every output and a log without
     * unexpected errors or mistyped options.
     */
    void verify(Path run) throws IOException {
        Path marker = run.resolve("vanadium-live-passed.txt");
        if (!Files.isRegularFile(marker) || !Files.readString(marker).strip().equals(this.mode)) {
            throw new IllegalStateException("Live checks/tick/save/shutdown did not complete; inspect " + run);
        }

        Path recording = run.resolve("live.jfr");
        if (this.jfr && (!Files.isRegularFile(recording) || Files.size(recording) == 0)) {
            throw new IllegalStateException("Missing JFR recording in " + run);
        }

        for (Map.Entry<String, Long> output : this.settings.outputs().entrySet()) {
            checkOutput(run, output.getKey(), output.getValue());
        }

        Path log = run.resolve("logs/latest.log");
        if (!Files.isRegularFile(log)) {
            throw new IllegalStateException("Missing server log in " + run);
        }

        this.checkLog(log);
    }

    private static void checkOutput(Path run, String path, long minimumLines) throws IOException {
        Path file = latest(run, path);
        if (file == null) {
            throw new IllegalStateException("Missing " + path + " in " + run);
        }

        try (BufferedReader reader = read(file)) {
            long lines = reader.lines().count();
            if (lines < minimumLines) {
                throw new IllegalStateException(
                        file + " has " + lines + " lines, expected at least " + minimumLines);
            }
        }
    }

    /** The last by name of the files that match the run-relative path, or null. */
    private static @Nullable Path latest(Path run, String path) throws IOException {
        int nameStart = path.lastIndexOf('/') + 1;
        Path directory = run.resolve(path.substring(0, nameStart));
        if (!Files.isDirectory(directory)) {
            return null;
        }

        Path latest = null;
        try (DirectoryStream<Path> matches = Files.newDirectoryStream(directory, path.substring(nameStart))) {
            for (Path match : matches) {
                if (Files.isRegularFile(match) && (latest == null || match.compareTo(latest) > 0)) {
                    latest = match;
                }
            }
        }
        return latest;
    }

    private void checkLog(Path log) throws IOException {
        List<String> expectedErrors = this.settings.expectedErrors();
        List<String> errors = new ArrayList<>();
        boolean hasUnknownOption = false;
        try (BufferedReader reader = read(log)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.contains("/ERROR]") || line.contains(" ERROR]")
                        || line.contains("Exception in server tick loop")) {
                    errors.add(line);
                }
                hasUnknownOption |= line.contains("is unknown and is ignored");
            }
        }

        List<String> unexpected = new ArrayList<>(errors);
        unexpected.removeIf(error -> expectedErrors.stream().anyMatch(error::contains));
        if (!unexpected.isEmpty()) {
            throw new IllegalStateException("Server logged " + unexpected.size() + " errors, the first is '"
                    + unexpected.getFirst() + "'; inspect " + log);
        }

        for (String expected : expectedErrors) {
            if (errors.stream().noneMatch(error -> error.contains(expected))) {
                throw new IllegalStateException("The error '" + expected + "' was not logged; inspect " + log);
            }
        }
        if (hasUnknownOption) {
            throw new IllegalStateException("An option of vanadium.toml has no such name; inspect " + log);
        }
    }

    /** Lenient, unlike the readers of {@link Files}: the lines of recordings are counted as well. */
    private static BufferedReader read(Path file) throws IOException {
        return new BufferedReader(new FileReader(file.toFile(), StandardCharsets.UTF_8));
    }
}
