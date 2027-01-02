package com.synsenetwork.vanadium.integration;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks the release jar of v3. */
final class DistributionTest {
    private static final String ROOT = "com/synsenetwork/vanadium/";

    private static ZipFile release() throws IOException {
        return new ZipFile(System.getProperty("vanadium.releaseJar"));
    }

    private static JsonObject json(ZipFile jar, String name) throws IOException {
        try (Reader reader = new InputStreamReader(jar.getInputStream(jar.getEntry(name)), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    @Test
    void manifestIsOfADedicatedServerModThatRunsWithoutTheModsOfV2() throws IOException {
        try (ZipFile jar = release()) {
            JsonObject manifest = json(jar, "fabric.mod.json");
            assertEquals(System.getProperty("vanadium.expectedVersion"), manifest.get("version").getAsString());
            assertEquals("server", manifest.get("environment").getAsString());
            assertEquals(Set.of("fabricloader", "fabric-api", "minecraft", "java"),
                    manifest.getAsJsonObject("depends").keySet());
            assertTrue(manifest.getAsJsonObject("breaks").keySet().containsAll(List.of("c2me", "lithium")));

            String accessWidener = manifest.get("accessWidener").getAsString();
            assertNotNull(jar.getEntry(accessWidener), "Access widener missing from release: " + accessWidener);

            JsonObject entrypoints = manifest.getAsJsonObject("entrypoints");
            assertEquals(Set.of("server"), entrypoints.keySet());
            for (JsonElement entrypoint : entrypoints.getAsJsonArray("server")) {
                String path = entrypoint.getAsString().replace('.', '/') + ".class";
                assertNotNull(jar.getEntry(path), "Entry point missing from release: " + path);
            }
        }
    }

    @Test
    void releaseNeedsNoNestedLibraries() throws IOException {
        try (ZipFile jar = release()) {
            JsonObject manifest = json(jar, "fabric.mod.json");
            assertTrue(!manifest.has("jars") || manifest.getAsJsonArray("jars").isEmpty());
            assertTrue(jar.stream().noneMatch(entry -> entry.getName().endsWith(".jar")));
        }
    }

    @Test
    void releaseHasNeitherFixturesNorClassesOfV2() throws IOException {
        try (ZipFile jar = release()) {
            List<String> names = jar.stream().map(ZipEntry::getName).toList();
            assertFalse(names.contains("worker-boundary.mixins.json"));
            assertFalse(names.contains("integration.mixins.json"));
            assertFalse(names.contains("com/synsenetwork/vanadium/turn/WorkerTurns.class"));
            for (String folder : List.of("boundary", "integration", "hubbench", "live", "removal", "roundtrip",
                    "compat", "tick", "stage")) {
                assertTrue(names.stream().noneMatch(name -> name.startsWith(ROOT + folder + "/")), folder);
            }
            assertTrue(names.stream().noneMatch(name -> name.endsWith("/ServerTerrainChecks.class")));
            assertTrue(names.stream().noneMatch(name -> name.endsWith("Test.class")
                    || name.endsWith("VanadiumMixinPlugin.class")));
        }
    }

    @Test
    void everyRegisteredMixinIsPresentInTheRelease() throws IOException {
        try (ZipFile jar = release()) {
            JsonObject config = json(jar, "vanadium.mixins.json");
            assertFalse(config.has("plugin"), "v2's mixin plugin is registered");
            String folder = config.get("package").getAsString().replace('.', '/');
            for (String section : List.of("mixins", "server")) {
                if (!config.has(section)) {
                    continue;
                }

                for (JsonElement mixin : config.getAsJsonArray(section)) {
                    String path = folder + "/" + mixin.getAsString().replace('.', '/') + ".class";
                    assertNotNull(jar.getEntry(path), "Registered mixin missing from release: " + path);
                }
            }
        }
    }
}
