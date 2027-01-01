package com.synsenetwork.vanadium.config

import com.electronwill.nightconfig.toml.TomlParser
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class ConfigFileTest {
    @TempDir
    lateinit var directory: Path

    private val oldFile = """
        enabled = true
        parallelChunkLoads = false
        isolation = 3
        batchPackets = false
    """.trimIndent()

    private fun read(text: String, warn: (String) -> Unit = {}) = ConfigFile.read(TomlParser().parse(text), "vanadium.toml", warn)

    @Test
    fun anOldFileWithARemovedOptionStillLoadsEverythingElse() {
        val config = read(oldFile)
        assertEquals(3, config.isolation)
        assertFalse(config.batchPackets)
        assertTrue(config.enabled)
        assertEquals(VanadiumConfig().slowWaveMillis, config.slowWaveMillis, "unset options keep their defaults")
        assertFalse(VanadiumConfig::class.java.declaredFields.any { it.name == "parallelChunkLoads" })
    }

    @Test
    fun aRemovedOptionWarnsOnceByName() {
        val warnings = ArrayList<String>()
        read(oldFile, warnings::add)
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("'parallelChunkLoads'" in warnings[0] && "removed" in warnings[0] && "vanadium.toml" in warnings[0], warnings[0])

        warnings.clear()
        read("isolation = 2", warnings::add)
        assertEquals(emptyList(), warnings)
    }

    @Test
    fun aMistypedOptionWarnsByName() {
        val warnings = ArrayList<String>()
        val config = read("isolaton = 7\nisolation = 3", warnings::add)
        assertEquals(3, config.isolation)
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("'isolaton'" in warnings[0] && "unknown" in warnings[0], warnings[0])
    }

    @Test
    fun retiredOptionsAreNotConfigFields() {
        val fields = VanadiumConfig::class.java.declaredFields.map { it.name }.toSet()
        for (key in ConfigFile.RETIRED.keys) assertFalse(key in fields, key)
    }

    @Test
    fun aWrittenFileReadsBackEveryOptionWithItsComment() {
        val config = VanadiumConfig()
        config.isolation = 5
        config.asyncPlayerIo = false
        config.idleWorkers = "hot"
        config.serialEntityTypes.addAll(listOf("minecraft:villager", "example:machine"))
        val file = directory.resolve("config/vanadium.toml")
        ConfigFile.write(config, file)

        val text = file.readText()
        assertTrue("# Master switch" in text, text)
        assertTrue(text.lines().all { it.length <= 100 || !it.startsWith("#") }, "comment lines are wrapped")
        val loaded = ConfigFile.load(file)
        for (field in VanadiumConfig::class.java.fields) {
            assertEquals(field.get(config), field.get(loaded), field.name)
        }
        assertTrue(loaded.isSerialEntity(net.minecraft.resources.Identifier.parse("example:machine")), "rules compile on load")
    }

    @Test
    fun aMissingFileGivesTheDefaults() {
        val loaded = ConfigFile.load(directory.resolve("absent.toml"))
        assertEquals(2, loaded.isolation)
        assertTrue(loaded.asyncPlayerIo)
        assertFalse(Files.exists(directory.resolve("absent.toml")), "load never writes")
    }

    @Test
    fun wrongTypesAndInvalidValuesAreRejectedByName() {
        for ((text, option) in listOf(
            "isolation = \"3\"" to "isolation",
            "isolation = 3.0" to "isolation",
            "isolation = 3000000000" to "isolation",
            "enabled = 1" to "enabled",
            "idleWorkers = 2" to "idleWorkers",
            "serialEntityTypes = [1]" to "serialEntityTypes",
            "serialEntityTypes = \"minecraft:pig\"" to "serialEntityTypes",
            "isolation = 0" to "isolation",
            "idleWorkers = \"warm\"" to "idleWorkers",
        )) {
            val error = assertFailsWith<IllegalArgumentException>(text) { read(text) }
            assertTrue(option in error.message.orEmpty(), "$text: ${error.message}")
        }
        assertFailsWith<IllegalArgumentException> { read("serialEntityTypes = [\"pig\"]") }
    }

    @Test
    fun malformedTomlFailsTheLoad() {
        val file = directory.resolve("vanadium.toml")
        file.writeText("isolation = \n")
        assertFailsWith<RuntimeException> { ConfigFile.load(file) }
    }
}
