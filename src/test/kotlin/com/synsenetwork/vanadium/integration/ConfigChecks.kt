package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.config.ConfigFile
import com.synsenetwork.vanadium.live.runCommand
import java.nio.file.Files
import net.minecraft.server.MinecraftServer

internal object ConfigChecks {
    fun run(server: MinecraftServer) {
        val file = ConfigFile.path()
        val saved = Files.readString(file)
        check("# Master switch" in saved) { "the startup config file was not written with its comments" }
        val original = Vanadium.config()
        try {
            // Valid TOML with an invalid value: the reload fails validation and logs a warning, not an error.
            Files.writeString(file, "isolation = 0\n")
            check(server.runCommand("vanadium reload") == 0) { "a config with isolation = 0 reloaded" }
            check(Vanadium.config() === original) { "failed reload replaced the running config" }
        } finally {
            Files.writeString(file, saved)
        }
        check(server.runCommand("vanadium reload") == 1)
        check(Vanadium.config() !== original) { "a successful reload kept the old config" }
        println("CONFIG_RELOAD_CHECKS_PASSED")
        checkRetiredOption(server)
    }

    /** A file that still sets a removed option reloads, ignores it and says so once. */
    private fun checkRetiredOption(server: MinecraftServer) {
        // Vanadium wrote the file at startup; top-level keys come first in TOML, so prepend the retired one.
        val file = ConfigFile.path()
        val saved = Files.readString(file)
        val retired = LogCapture { message -> if ("Config option 'parallelChunkLoads'" in message) "retired" else null }
        try {
            Files.writeString(file, "parallelChunkLoads = false\nslowWaveMillis = 7\n" + saved.replace(Regex("(?m)^slowWaveMillis\\s*=.*\n"), ""))
            check(server.runCommand("vanadium reload") == 1) { "a config with a removed option did not reload" }
            check(Vanadium.config().slowWaveMillis == 7) { "the rest of a config with a removed option was not applied" }
            retired.mark("reloaded")
            val seen = retired.until("reloaded")
            check(seen == listOf("retired")) { "expected one removal warning for parallelChunkLoads, got $seen" }
        } finally {
            retired.close()
            Files.writeString(file, saved)
        }
        check(server.runCommand("vanadium reload") == 1)
        println("RETIRED_CONFIG_OPTION_CHECKS_PASSED")
    }
}
