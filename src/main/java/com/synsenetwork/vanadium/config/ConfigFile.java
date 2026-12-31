package com.synsenetwork.vanadium.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.core.io.WritingMode;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.electronwill.nightconfig.toml.TomlParser;
import com.electronwill.nightconfig.toml.TomlWriter;
import com.synsenetwork.vanadium.Vanadium;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * {@code config/vanadium.toml}: every {@link ConfigOption} is one top-level key, written with its {@link Comment}.
 * Other keys are ignored, so an old file still loads; each load (startup, {@code /vanadium reload}) warns once for
 * every such key, and for a {@link #RETIRED} one says what happens instead. A successful startup load rewrites the
 * file, which adds new options with their defaults and drops the other keys.
 */
public final class ConfigFile {
    /** Removed options, with what happens instead. */
    static final Map<String, String> RETIRED = Map.of(
            "parallelChunkLoads", "chunks always load on the server thread",
            "consolidateFlushes", "batchPackets batches whole packets, not only their flushes",
            "parallelDimensions", "the dimensions always tick together",
            "detailedTickDiagnostics", "reports of slow waves show what each thread runs by its stack");

    /** Comment lines are wrapped to this width, {@code # } included. */
    private static final int COMMENT_COLUMNS = 100;

    private ConfigFile() {
    }

    public static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("vanadium.toml");
    }

    /**
     * The startup config. A file that fails to load is left untouched and the defaults apply until it is fixed and
     * reloaded; a missing file is created.
     */
    public static VanadiumConfig loadAtStartup() {
        Path file = path();
        VanadiumConfig config;
        try {
            config = load(file);
        } catch (Exception e) {
            Vanadium.LOGGER.error("Failed to load {}; using the default options until it is fixed and reloaded", file,
                    e);
            return new VanadiumConfig();
        }

        try {
            write(config, file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return config;
    }

    /**
     * The validated options in {@code file}, or the defaults when it does not exist. Throws on a malformed or invalid
     * file.
     */
    public static VanadiumConfig load(Path file) throws IOException {
        if (!Files.exists(file)) {
            return new VanadiumConfig();
        }

        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return read(new TomlParser().parse(reader), file.getFileName().toString(), Vanadium.LOGGER::warn);
        }
    }

    /** Writes every option of {@code config} with its comment, replacing {@code file} atomically. */
    static void write(VanadiumConfig config, Path file) throws IOException {
        CommentedConfig toml = TomlFormat.newConfig(LinkedHashMap::new);
        for (ConfigOption option : ConfigOption.ALL) {
            toml.set(option.name(), option.get(config));
            String comment = option.comment();
            if (comment != null) {
                toml.setComment(option.name(), wrap(comment));
            }
        }

        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        new TomlWriter().write(toml, file, WritingMode.REPLACE_ATOMIC, StandardCharsets.UTF_8);
    }

    /**
     * The validated config that {@code toml} describes; options it does not set keep their defaults. Throws when a
     * value has the wrong type or fails {@link VanadiumConfig#validate}. A seam for testing the file format without
     * Fabric.
     */
    static VanadiumConfig read(UnmodifiableConfig toml, String file, Consumer<String> warn) {
        for (UnmodifiableConfig.Entry entry : toml.entrySet()) {
            String key = entry.getKey();
            String instead = RETIRED.get(key);
            if (instead != null) {
                warn.accept("Config option '" + key + "' in " + file + " was removed and is ignored: " + instead);
            } else if (ConfigOption.ALL.stream().noneMatch(option -> option.name().equals(key))) {
                warn.accept("Config option '" + key + "' in " + file + " is unknown and is ignored");
            }
        }

        VanadiumConfig config = new VanadiumConfig();
        for (ConfigOption option : ConfigOption.ALL) {
            Object value = toml.get(List.of(option.name()));
            if (value != null) {
                option.set(config, convert(option, value, file));
            }
        }
        config.validate();
        return config;
    }

    /** {@code value} as the type of {@code option}; throws, naming the option, when the file gave another type. */
    private static Object convert(ConfigOption option, Object value, String file) {
        Class<?> type = option.type();
        String expected;
        if (type == boolean.class) {
            if (value instanceof Boolean) {
                return value;
            }

            expected = "true or false";
        } else if (type == int.class) {
            if (value instanceof Integer) {
                return value;
            }
            // The parser gives a Long for what doesn't fit into an Integer, and may for what does.
            if (value instanceof Long number && number == number.intValue()) {
                return number.intValue();
            }

            expected = "an integer";
        } else if (type == String.class) {
            if (value instanceof String) {
                return value;
            }

            expected = "a string";
        } else if (type == List.class) {
            if (value instanceof List<?> list && list.stream().allMatch(String.class::isInstance)) {
                return new ArrayList<>(list);
            }

            expected = "a list of strings";
        } else {
            throw new IllegalStateException("Unsupported config option type: " + type.getName());
        }
        throw new IllegalArgumentException(
                option.name() + " in " + file + " must be " + expected + " (got " + value + ")");
    }

    /**
     * {@code text} as lines of at most {@link #COMMENT_COLUMNS} columns once the writer adds {@code #}; a longer word
     * keeps its own line. Every line starts with the space that separates it from the {@code #}.
     */
    private static String wrap(String text) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" +")) {
            // Two more columns: the # and the space before the word.
            if (!line.isEmpty() && line.length() + word.length() + 2 > COMMENT_COLUMNS) {
                lines.add(line.toString());
                line.setLength(0);
            }
            line.append(' ').append(word);
        }
        lines.add(line.toString());
        return String.join("\n", lines);
    }
}
