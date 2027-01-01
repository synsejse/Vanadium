package com.synsenetwork.vanadium.mixin;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link VanadiumMixinPlugin} matches mixins and hooks by string, so a rename or move that misses one silently drops
 * the synchronize bits, the {@code randValue} rewrite or a hook check.
 */
final class VanadiumMixinPluginTest {
    private final JsonObject config = MixinClasses.config("vanadium.mixins.json");

    VanadiumMixinPluginTest() throws IOException {
    }

    @Test
    void pluginIsRegistered() {
        assertEquals(VanadiumMixinPlugin.class.getName(), this.config.get("plugin").getAsString());
    }

    @Test
    void mixinNamesAreRegistered() {
        List<String> registered = MixinClasses.registered(this.config);
        for (String name : List.of(VanadiumMixinPlugin.SYNC_ALL, VanadiumMixinPlugin.RAND_VALUE,
                VanadiumMixinPlugin.POI_TAKE_AT)) {
            assertTrue(registered.contains(name), name + " is not in vanadium.mixins.json");
        }
    }

    @Test
    void optionalHookExists() throws IOException {
        assertHasMethod(VanadiumMixinPlugin.POI_TAKE_AT, VanadiumMixinPlugin.TAKE_AT_HOOK);
    }

    private static void assertHasMethod(String owner, String name) throws IOException {
        assertTrue(MixinClasses.read(owner).methods.stream().anyMatch(method -> method.name.equals(name)),
                owner + " has no " + name);
    }

    @Test
    void unsynchronizedMethodsBelongToSyncAllTargets() throws IOException {
        List<String> targets = MixinClasses.targets(MixinClasses.read(VanadiumMixinPlugin.SYNC_ALL));
        for (String entry : VanadiumMixinPlugin.UNSYNCHRONIZED) {
            String owner = entry.substring(0, entry.indexOf('#'));
            assertTrue(targets.contains(owner.replace('.', '/')), owner + " is not a SyncAllMixin target");
            assertHasMethod(owner, entry.substring(entry.indexOf('#') + 1));
        }
    }
}
