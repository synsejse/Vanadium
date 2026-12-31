package com.synsenetwork.vanadium.config;

import com.electronwill.nightconfig.toml.TomlParser;
import com.synsenetwork.vanadium.tick.IdleWorkers;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConfigFileTest {
    private static final String OLD_FILE = """
            enabled = true
            parallelChunkLoads = false
            isolation = 3
            batchPackets = false""";

    @TempDir
    Path directory;

    @Test
    void anOldFileWithARemovedOptionStillLoadsEverythingElse() {
        VanadiumConfig config = read(OLD_FILE);
        assertEquals(3, config.isolation);
        assertFalse(config.batchPackets);
        assertTrue(config.enabled);
        assertEquals(new VanadiumConfig().slowWaveMillis, config.slowWaveMillis, "unset options keep their defaults");
        assertFalse(declaredFields().contains("parallelChunkLoads"));
    }

    private static VanadiumConfig read(String text) {
        return read(text, _ -> {
        });
    }

    private static VanadiumConfig read(String text, Consumer<String> warn) {
        return ConfigFile.read(new TomlParser().parse(text), "vanadium.toml", warn);
    }

    private static Set<String> declaredFields() {
        return Arrays.stream(VanadiumConfig.class.getDeclaredFields()).map(Field::getName).collect(Collectors.toSet());
    }

    @Test
    void aRemovedOptionWarnsOnceByName() {
        List<String> warnings = new ArrayList<>();
        read(OLD_FILE, warnings::add);
        assertEquals(1, warnings.size(), warnings.toString());
        String warning = warnings.getFirst();
        assertTrue(warning.contains("'parallelChunkLoads'") && warning.contains("removed")
                && warning.contains("vanadium.toml"), warning);

        warnings.clear();
        read("isolation = 2", warnings::add);
        assertEquals(List.of(), warnings);
    }

    @Test
    void aMistypedOptionWarnsByName() {
        List<String> warnings = new ArrayList<>();
        VanadiumConfig config = read("isolaton = 7\nisolation = 3", warnings::add);
        assertEquals(3, config.isolation);
        assertEquals(1, warnings.size(), warnings.toString());
        String warning = warnings.getFirst();
        assertTrue(warning.contains("'isolaton'") && warning.contains("unknown"), warning);
    }

    @Test
    void retiredOptionsAreNotConfigFields() {
        Set<String> fields = declaredFields();
        for (String key : ConfigFile.RETIRED.keySet()) {
            assertFalse(fields.contains(key), key);
        }
    }

    @Test
    void aWrittenFileReadsBackEveryOptionWithItsComment() throws IOException, IllegalAccessException {
        VanadiumConfig config = new VanadiumConfig();
        config.isolation = 5;
        config.asyncPlayerIo = false;
        config.idleWorkers = IdleWorkers.HOT;
        config.serialEntityTypes.addAll(List.of("minecraft:villager", "example:machine"));
        Path file = this.directory.resolve("config/vanadium.toml");
        ConfigFile.write(config, file);

        String text = Files.readString(file);
        assertTrue(text.contains("# Master switch"), text);
        assertTrue(text.lines().allMatch(line -> line.length() <= 100 || !line.startsWith("#")),
                "comment lines are wrapped");
        VanadiumConfig loaded = ConfigFile.load(file);
        for (Field field : VanadiumConfig.class.getFields()) {
            assertEquals(field.get(config), field.get(loaded), field.getName());
        }
        assertTrue(loaded.serialEntities().contains(Identifier.parse("example:machine")),
                "the types are not in effect once loaded");
    }

    @Test
    void aMissingFileGivesTheDefaults() throws IOException {
        Path file = this.directory.resolve("absent.toml");
        VanadiumConfig loaded = ConfigFile.load(file);
        assertEquals(2, loaded.isolation);
        assertTrue(loaded.asyncPlayerIo);
        assertFalse(Files.exists(file), "load never writes");
    }

    @Test
    void wrongTypesAndInvalidValuesAreRejectedByName() {
        assertRejected("isolation = \"3\"", "isolation");
        assertRejected("isolation = 3.0", "isolation");
        assertRejected("isolation = 3000000000", "isolation");
        assertRejected("enabled = 1", "enabled");
        assertRejected("idleWorkers = 2", "idleWorkers");
        assertRejected("serialEntityTypes = [1]", "serialEntityTypes");
        assertRejected("serialEntityTypes = \"minecraft:pig\"", "serialEntityTypes");
        assertRejected("isolation = 0", "isolation");
        assertRejected("idleWorkers = \"warm\"", "idleWorkers");
        assertThrows(IllegalArgumentException.class, () -> read("serialEntityTypes = [\"pig\"]"));
    }

    @Test
    void modesAreReadWhateverTheirCase() {
        assertEquals(IdleWorkers.HOT, read("idleWorkers = \" Hot \"").idleWorkers);
        assertEquals(IdleWorkers.BALANCED, read("idleWorkers = \"balanced\"").idleWorkers);
    }

    private static void assertRejected(String text, String option) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> read(text), text);
        assertTrue(error.getMessage().contains(option), text + ": " + error.getMessage());
    }

    @Test
    void malformedTomlFailsTheLoad() throws IOException {
        Path file = this.directory.resolve("vanadium.toml");
        Files.writeString(file, "isolation = \n");
        assertThrows(RuntimeException.class, () -> ConfigFile.load(file));
    }
}
