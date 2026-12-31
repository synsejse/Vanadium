package com.synsenetwork.vanadium.packaging;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.classfile.ClassFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DistributionTest {
    private static final String ROOT = "com/synsenetwork/vanadium/";

    @Test
    void concurrentMapLibraryIsDeclaredAndBundled() throws IOException {
        try (ZipFile jar = release()) {
            List<String> libraries = new ArrayList<>();
            for (JsonElement nested : json(jar, "fabric.mod.json").getAsJsonArray("jars")) {
                String path = nested.getAsJsonObject().get("file").getAsString();
                if (path.substring(path.lastIndexOf('/') + 1).startsWith("jctools-core-")) {
                    libraries.add(path);
                }
            }
            assertEquals(1, libraries.size(), libraries.toString());
            ZipEntry entry = jar.getEntry(libraries.getFirst());
            assertNotNull(entry, "Declared JCTools dependency missing from release");
            try (ZipInputStream library = new ZipInputStream(jar.getInputStream(entry))) {
                assertTrue(contains(library, "org/jctools/maps/NonBlockingHashMapLong.class"),
                        "Bundled jar does not provide the primitive concurrent map");
            }
        }
    }

    private static ZipFile release() throws IOException {
        return new ZipFile(System.getProperty("vanadium.releaseJar"));
    }

    private static JsonObject json(ZipFile jar, String name) throws IOException {
        try (Reader reader = new InputStreamReader(jar.getInputStream(jar.getEntry(name)), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    private static boolean contains(ZipInputStream archive, String name) throws IOException {
        ZipEntry entry = archive.getNextEntry();
        while (entry != null) {
            if (entry.getName().equals(name)) {
                return true;
            }

            entry = archive.getNextEntry();
        }
        return false;
    }

    @Test
    void releaseContainsOnlyProductionCodeWithMatchingMetadata() throws IOException {
        try (ZipFile jar = release()) {
            List<String> names = jar.stream().map(ZipEntry::getName).toList();
            for (String fixtures : List.of("integration", "featurebench", "mixedbench", "crowdbench", "coldexplosion",
                    "live", "packaging")) {
                assertTrue(names.stream().noneMatch(name -> name.startsWith(ROOT + fixtures + "/")),
                        "Test fixtures or their automatic server shutdown helper leaked into the release");
            }
            assertTrue(names.stream().noneMatch(name -> name.endsWith("Test.class") || name.endsWith("Bench.class")),
                    "JUnit test classes or benchmarks leaked into the release");

            JsonObject metadata = json(jar, "fabric.mod.json");
            assertEquals(System.getProperty("vanadium.expectedVersion"), metadata.get("version").getAsString());
            JsonObject dependencies = metadata.getAsJsonObject("depends");
            assertEquals(System.getProperty("vanadium.expectedMinecraft"), dependencies.get("minecraft").getAsString());
            assertTrue(dependencies.has("c2me"));

            for (String name : names) {
                if (!name.endsWith(".class") || !name.startsWith(ROOT)) {
                    continue;
                }

                try (InputStream input = jar.getInputStream(jar.getEntry(name))) {
                    byte[] header = input.readNBytes(8);
                    assertEquals(ClassFile.JAVA_25_VERSION, (header[6] & 0xFF) * 256 + (header[7] & 0xFF), name);
                }
            }
        }
    }

    @Test
    void everyRegisteredMixinIsPresentInTheRelease() throws IOException {
        try (ZipFile jar = release()) {
            JsonObject config = json(jar, "vanadium.mixins.json");
            String folder = config.get("package").getAsString().replace('.', '/');
            for (String section : List.of("mixins", "client", "server")) {
                JsonArray mixins = config.getAsJsonArray(section);
                if (mixins == null) {
                    continue;
                }

                for (JsonElement mixin : mixins) {
                    String path = folder + "/" + mixin.getAsString().replace('.', '/') + ".class";
                    assertNotNull(jar.getEntry(path), "Registered mixin missing from release: " + path);
                }
            }
        }
    }
}
