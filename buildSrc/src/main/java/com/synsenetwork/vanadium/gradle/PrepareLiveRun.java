package com.synsenetwork.vanadium.gradle;

import org.gradle.api.Action;
import org.gradle.api.Task;
import org.gradle.api.provider.Provider;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Writes a fresh live-run directory. */
public final class PrepareLiveRun implements Action<Task> {
    private static final String FLAT_WORLD = """
            {"layers":[{"height":1,"block":"minecraft:bedrock"},{"height":2,"block":"minecraft:dirt"},\
            {"height":1,"block":"minecraft:grass_block"}],"biome":"minecraft:plains","structure_overrides":[]}""";

    private final Path run;
    private final boolean configurationCache;
    private final Path eula;
    private final List<File> runtimeMods;
    private final Path fixture;

    /** Read only when the run starts (see {@link LiveLaunch}). */
    private final Provider<ServerSettings> settings;

    /**
     * @param run                a directory that doesn't exist yet
     * @param configurationCache whether this build uses Gradle's
     * @param eula               the accepted one
     * @param fixture            the jar of the test mod
     */
    public PrepareLiveRun(File run, boolean configurationCache, File eula, List<File> runtimeMods, File fixture,
                          Provider<ServerSettings> settings) {
        this.run = run.toPath();
        this.configurationCache = configurationCache;
        this.eula = eula.toPath();
        this.runtimeMods = runtimeMods;
        this.fixture = fixture.toPath();
        this.settings = settings;
    }

    @Override
    public void execute(Task task) {
        checkConfigurationCache(this.configurationCache);
        try {
            this.prepare();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        task.getLogger().lifecycle("Isolated live run: {}", this.run);
    }

    static void checkConfigurationCache(boolean configurationCache) {
        if (configurationCache) {
            throw new IllegalStateException(
                    "Live runs require --no-configuration-cache for fresh launch directories");
        }
    }

    /** Creates the directory with what every server reads, with or without mods. */
    static void prepareServer(Path run, Path eula, ServerSettings settings) throws IOException {
        if (!Files.isRegularFile(eula)
                || Files.readAllLines(eula).stream().noneMatch(line -> line.strip().equals("eula=true"))) {
            throw new IllegalStateException(
                    "Accept the Minecraft EULA in .vanadium/eula.txt before running live tests");
        }
        if (Files.exists(run)) {
            throw new IllegalStateException("Refusing to reuse a live-test world: " + run);
        }

        Files.createDirectories(run);
        Files.copy(eula, run.resolve("eula.txt"));
        Map<String, String> properties = isolatedDefaults();
        properties.putAll(settings.serverProperties());
        write(run.resolve("server.properties"), properties, "=");
    }

    private void prepare() throws IOException {
        ServerSettings settings = this.settings.get();
        prepareServer(this.run, this.eula, settings);

        Path mods = Files.createDirectories(this.run.resolve("mods"));
        Path config = Files.createDirectories(this.run.resolve("config"));
        for (File mod : this.runtimeMods) {
            Files.copy(mod.toPath(), mods.resolve(mod.getName()));
        }
        Files.copy(this.fixture, mods.resolve(this.fixture.getFileName()));

        if (!settings.vanadium().isEmpty()) {
            write(config.resolve("vanadium.toml"), settings.vanadium(), " = ");
        }
        if (settings.c2meParallelism() != null) {
            Files.writeString(config.resolve("c2me.toml"),
                    "version = 3\nglobalExecutorParallelism = " + settings.c2meParallelism() + "\n");
        }
    }

    private static Map<String, String> isolatedDefaults() throws IOException {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("server-ip", "127.0.0.1");
        properties.put("server-port", String.valueOf(freePort()));
        properties.put("online-mode", "true");
        properties.put("level-seed", "12345");
        properties.put("level-type", "minecraft:flat");
        properties.put("generator-settings", FLAT_WORLD);
        properties.put("max-tick-time", "60000");
        properties.put("view-distance", "4");
        properties.put("simulation-distance", "4");
        properties.put("max-players", "1");
        properties.put("spawn-protection", "0");
        properties.put("pause-when-empty-seconds", "-1");
        return properties;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void write(Path file, Map<String, String> entries, String separator) throws IOException {
        StringBuilder text = new StringBuilder();
        entries.forEach((key, value) -> text.append(key).append(separator).append(value).append('\n'));
        Files.writeString(file, text);
    }
}
