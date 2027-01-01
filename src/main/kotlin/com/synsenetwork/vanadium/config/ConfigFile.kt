package com.synsenetwork.vanadium.config

import com.electronwill.nightconfig.core.UnmodifiableConfig
import com.electronwill.nightconfig.core.io.WritingMode
import com.electronwill.nightconfig.toml.TomlFormat
import com.electronwill.nightconfig.toml.TomlParser
import com.electronwill.nightconfig.toml.TomlWriter
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import net.fabricmc.loader.api.FabricLoader
import org.apache.logging.log4j.LogManager

/**
 * `config/vanadium.toml`: every public field of [VanadiumConfig] is one top-level key, written with its [Comment].
 * Other keys are ignored, so an old file still loads; each load (startup, `/vanadium reload`) warns once for every
 * such key, and for a [RETIRED] one says what happens instead. A successful startup load rewrites the file, which adds
 * new options with their defaults and drops the other keys.
 */
object ConfigFile {
    private val LOGGER = LogManager.getLogger("Vanadium")

    /** Comment lines are wrapped to this width, `# ` included. */
    private const val COMMENT_COLUMNS = 100

    val path: Path get() = FabricLoader.getInstance().configDir.resolve("vanadium.toml")

    /** Removed options, with what happens instead. */
    val RETIRED: Map<String, String> = linkedMapOf(
        "parallelChunkLoads" to "chunks always load on the server thread",
        "consolidateFlushes" to "batchPackets batches whole packets, not only their flushes",
        "parallelDimensions" to "the dimensions always tick together",
    )

    /** The options, in declaration order: public instance fields that are not transient. */
    private val fields: List<Field> = VanadiumConfig::class.java.declaredFields.filter { field ->
        val modifiers = field.modifiers
        Modifier.isPublic(modifiers) && !Modifier.isStatic(modifiers) && !Modifier.isTransient(modifiers)
    }

    /**
     * The startup config. A file that fails to load is left untouched and the defaults apply until it is fixed and
     * reloaded; a missing file is created.
     */
    fun loadAtStartup(): VanadiumConfig {
        val file = path
        val config = try {
            load(file)
        } catch (e: Exception) {
            LOGGER.error("Failed to load {}; using the default options until it is fixed and reloaded", file, e)
            return VanadiumConfig()
        }
        write(config, file)
        return config
    }

    /** The validated options in [file], or the defaults when it does not exist. Throws on a malformed or invalid file. */
    fun load(file: Path): VanadiumConfig {
        if (!Files.exists(file)) return VanadiumConfig()
        val toml = Files.newBufferedReader(file, StandardCharsets.UTF_8).use { TomlParser().parse(it) }
        return read(toml, file.fileName.toString())
    }

    /** Writes every option of [config] with its comment, replacing [file] atomically. */
    fun write(config: VanadiumConfig, file: Path) {
        val toml = TomlFormat.newConfig(::LinkedHashMap)
        for (field in fields) {
            toml.set<Any>(field.name, field.get(config))
            val comment = field.getAnnotation(Comment::class.java)
            if (comment != null) toml.setComment(field.name, wrap(comment.value))
        }
        val parent = file.parent
        if (parent != null) Files.createDirectories(parent)
        TomlWriter().write(toml, file, WritingMode.REPLACE_ATOMIC, StandardCharsets.UTF_8)
    }

    /**
     * The validated config [toml] describes; options it does not set keep their defaults. Throws when a value has
     * the wrong type or fails [VanadiumConfig.validate]. A seam for testing the file format without Fabric.
     */
    internal fun read(toml: UnmodifiableConfig, file: String, warn: (String) -> Unit = LOGGER::warn): VanadiumConfig {
        for (entry in toml.entrySet()) {
            val key = entry.key
            val reason = RETIRED[key]
            when {
                reason != null -> warn("Config option '$key' in $file was removed and is ignored: $reason")
                fields.none { it.name == key } -> warn("Config option '$key' in $file is unknown and is ignored")
            }
        }
        val config = VanadiumConfig()
        for (field in fields) {
            val value = toml.get<Any?>(listOf(field.name)) ?: continue
            field.set(config, convert(field, value, file))
        }
        config.validate()
        return config
    }

    /** [value] as the type of [field]; throws, naming the option, when the file gave another type. */
    private fun convert(field: Field, value: Any, file: String): Any {
        val expected: String
        when (field.type) {
            java.lang.Boolean.TYPE -> {
                if (value is Boolean) return value
                expected = "true or false"
            }
            Integer.TYPE -> {
                // The parser gives Int or Long by magnitude.
                if ((value is Int || value is Long) && (value as Number).toLong() in Int.MIN_VALUE..Int.MAX_VALUE) return value.toInt()
                expected = "an integer"
            }
            String::class.java -> {
                if (value is String) return value
                expected = "a string"
            }
            List::class.java -> {
                if (value is List<*> && value.all { it is String }) return value.mapTo(ArrayList()) { it as String }
                expected = "a list of strings"
            }
            else -> error("Unsupported config option type: ${field.type.name}")
        }
        throw IllegalArgumentException("${field.name} in $file must be $expected (got $value)")
    }

    /** [text] as lines of at most [COMMENT_COLUMNS] columns once the writer adds `# `; a longer word keeps its own line. */
    private fun wrap(text: String): String {
        val width = COMMENT_COLUMNS - 2
        val lines = ArrayList<String>()
        val line = StringBuilder()
        for (word in text.split(' ').filter { it.isNotEmpty() }) {
            if (line.isNotEmpty() && line.length + 1 + word.length > width) {
                lines.add(line.toString())
                line.setLength(0)
            }
            if (line.isNotEmpty()) line.append(' ')
            line.append(word)
        }
        if (line.isNotEmpty()) lines.add(line.toString())
        return lines.joinToString("\n") { " $it" }
    }
}
