package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.ConfigFile;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.LiveServer.runCommand;

/** The config file as an admin edits it while the server runs, and reloads it. */
final class ConfigChecks {
    private final MinecraftServer server;
    private final Path file = ConfigFile.path();

    ConfigChecks(MinecraftServer server) {
        this.server = server;
    }

    void run() {
        try {
            // Vanadium wrote it at startup.
            String saved = Files.readString(this.file);
            check(saved.contains("# Master switch"), "the startup config file was not written with its comments");
            this.checkReload(saved);
            this.checkRetiredOption(saved);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void checkReload(String saved) throws IOException {
        VanadiumConfig original = Vanadium.config();
        try {
            // Valid TOML with an invalid value: the reload fails validation and logs a warning, not an error.
            Files.writeString(this.file, "isolation = 0\n");
            check(runCommand(this.server, "vanadium reload") == 0, "a config with isolation = 0 reloaded");
            check(Vanadium.config() == original, "failed reload replaced the running config");
        } finally {
            Files.writeString(this.file, saved);
        }
        check(runCommand(this.server, "vanadium reload") == 1, "the config from the startup did not reload");
        check(Vanadium.config() != original, "a successful reload kept the old config");
        System.out.println("CONFIG_RELOAD_CHECKS_PASSED");
    }

    /** A file that still sets a removed option reloads, ignores it and says so once. */
    private void checkRetiredOption(String saved) throws IOException {
        try (LogCapture retired = new LogCapture(message ->
                message.contains("Config option 'parallelChunkLoads'") ? "retired" : null)) {
            // Top-level keys come first in TOML.
            Files.writeString(this.file, "parallelChunkLoads = false\nslowWaveMillis = 7\n"
                    + saved.replaceAll("(?m)^slowWaveMillis\\s*=.*\n", ""));
            check(runCommand(this.server, "vanadium reload") == 1, "a config with a removed option did not reload");
            check(Vanadium.config().slowWaveMillis == 7,
                    "the rest of a config with a removed option was not applied");
            retired.mark("reloaded");
            List<String> seen = retired.until("reloaded");
            check(seen.equals(List.of("retired")),
                    "expected one removal warning for parallelChunkLoads, got " + seen);
        } finally {
            Files.writeString(this.file, saved);
        }
        check(runCommand(this.server, "vanadium reload") == 1, "the config from the startup did not reload");
        System.out.println("RETIRED_CONFIG_OPTION_CHECKS_PASSED");
    }
}
