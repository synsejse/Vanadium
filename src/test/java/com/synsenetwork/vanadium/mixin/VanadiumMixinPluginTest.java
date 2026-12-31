package com.synsenetwork.vanadium.mixin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link VanadiumMixinPlugin} matches mixins, hooks and the per-thread {@code randValue} holder by string, so a rename
 * or move that misses one silently drops the synchronize bits, the {@code randValue} rewrite or a hook check.
 */
final class VanadiumMixinPluginTest {
    private static final ClassLoader RESOURCES = VanadiumMixinPluginTest.class.getClassLoader();

    private final JsonObject config;

    VanadiumMixinPluginTest() throws IOException {
        try (Reader reader = new InputStreamReader(
                RESOURCES.getResourceAsStream("vanadium.mixins.json"), StandardCharsets.UTF_8)) {
            this.config = JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    @Test
    void pluginIsRegistered() {
        assertEquals(VanadiumMixinPlugin.class.getName(), this.config.get("plugin").getAsString());
    }

    @Test
    void mixinNamesAreRegistered() throws IOException {
        Set<String> registered = new HashSet<>();
        for (JsonElement mixin : this.config.getAsJsonArray("mixins")) {
            registered.add(this.config.get("package").getAsString() + "." + mixin.getAsString());
        }
        for (String name : List.of(VanadiumMixinPlugin.SYNC_ALL, VanadiumMixinPlugin.RAND_VALUE,
                VanadiumMixinPlugin.POI_TAKE_AT, VanadiumMixinPlugin.POI_UNLOAD)) {
            assertTrue(registered.contains(name), name + " is not in vanadium.mixins.json");
            read(name);
        }
    }

    /** @param name with dots or, as in bytecode, with slashes */
    private static ClassNode read(String name) throws IOException {
        try (InputStream stream = RESOURCES.getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (stream == null) {
                throw new IOException("Missing class " + name);
            }

            ClassNode node = new ClassNode();
            new ClassReader(stream).accept(node, ClassReader.SKIP_CODE);
            return node;
        }
    }

    @Test
    void optionalHooksExist() throws IOException {
        assertHasMethod(VanadiumMixinPlugin.POI_TAKE_AT, VanadiumMixinPlugin.TAKE_AT_HOOK);
        assertHasMethod(VanadiumMixinPlugin.POI_UNLOAD, VanadiumMixinPlugin.SHOULD_UNLOAD_POI_HOOK);
    }

    private static void assertHasMethod(String owner, String name) throws IOException {
        assertTrue(read(owner).methods.stream().anyMatch(method -> method.name.equals(name)),
                owner + " has no " + name);
    }

    @Test
    void randValueStateHasStaticAccessors() throws IOException {
        ClassNode state = read(VanadiumMixinPlugin.RAND_VALUE_STATE);
        assertHasStaticMethod(state, "get", VanadiumMixinPlugin.RAND_VALUE_GET);
        assertHasStaticMethod(state, "set", VanadiumMixinPlugin.RAND_VALUE_SET);
    }

    private static void assertHasStaticMethod(ClassNode owner, String name, String descriptor) {
        assertTrue(owner.methods.stream().anyMatch(method -> method.name.equals(name) && method.desc.equals(descriptor)
                && (method.access & Opcodes.ACC_STATIC) != 0), owner.name + " has no static " + name + descriptor);
    }

    @Test
    void unsynchronizedMethodsBelongToSyncAllTargets() throws IOException {
        AnnotationNode annotation = read(VanadiumMixinPlugin.SYNC_ALL).invisibleAnnotations.stream()
                .filter(candidate -> candidate.desc.endsWith("/Mixin;")).findFirst().orElseThrow();
        // The elements' names and values take turns.
        List<?> value = (List<?>) annotation.values.get(annotation.values.indexOf("value") + 1);
        List<String> targets = value.stream().map(type -> ((Type) type).getClassName()).toList();
        for (String entry : VanadiumMixinPlugin.UNSYNCHRONIZED) {
            String owner = entry.substring(0, entry.indexOf('#'));
            assertTrue(targets.contains(owner), owner + " is not a SyncAllMixin target");
            assertHasMethod(owner, entry.substring(entry.indexOf('#') + 1));
        }
    }
}
