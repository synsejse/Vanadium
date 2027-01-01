package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.ConfigFile;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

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

            Files.writeString(this.file, saved.replaceAll("(?m)^slowWaveMillis\\s*=.*", "slowWaveMillis = 7"));
            check(runCommand(this.server, "vanadium reload") == 1,
                    "a config with another slowWaveMillis did not reload");
            check(Vanadium.config().slowWaveMillis == 7, "the reload did not apply the option that changed");
        } finally {
            Files.writeString(this.file, saved);
        }
        check(runCommand(this.server, "vanadium reload") == 1, "the config from the startup did not reload");
        check(Vanadium.config() != original, "a successful reload kept the old config");
    }
}
