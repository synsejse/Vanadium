package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Field;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Minecraft's autosaves during the measured time, one of which {@link Survival} brings forward: it would come every
 * five minutes, and most runs are shorter. Server thread.
 */
final class Autosaves {
    /** Private in Minecraft, which saves in the tick that gets it to 0. */
    private static final Field TICKS_UNTIL_AUTOSAVE = Reflection.field(MinecraftServer.class, "ticksUntilAutosave");

    private final MinecraftServer server;

    private boolean measuring;
    private int requested;
    private int begun;
    private long beginNanos;

    /** How long the levels keep the server thread, after the players' files. V2 and v3 save parts of them later. */
    private final Distribution times = new Distribution();

    Autosaves(MinecraftServer server) {
        this.server = server;
    }

    void begin() {
        this.measuring = true;
    }

    /** Makes the next tick end with an autosave. */
    void request() {
        this.requested++;
        Reflection.set(TICKS_UNTIL_AUTOSAVE, this.server, 1);
    }

    /** An autosave neither flushes nor ignores {@code /save-off}, unlike all others here. */
    void noteBegin(boolean flush, boolean force) {
        if (this.measuring && !flush && !force) {
            this.begun++;
            this.beginNanos = System.nanoTime();
        }
    }

    void noteEnd(boolean flush, boolean force) {
        if (this.measuring && !flush && !force) {
            this.times.add(System.nanoTime() - this.beginNanos);
        }
    }

    JsonObject report() {
        JsonObject json = new JsonObject();
        json.addProperty("requested", this.requested);
        json.addProperty("begun", this.begun);
        json.add("levelsOnServerThread", this.times.millis());
        return json;
    }

    void checkWorked() {
        check(this.times.count() > 0, "no autosave took place");
    }
}
