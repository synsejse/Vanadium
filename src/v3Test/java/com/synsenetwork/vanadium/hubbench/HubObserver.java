package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * What a run can only count on the server that it measures: {@link TurnObserver} knows v3's turns, and
 * {@link TickObserver} Minecraft's own ticks. Everything else of the benchmark is the same for all of them. Server
 * thread.
 */
interface HubObserver {
    /** Creates the observer of a run. */
    @FunctionalInterface
    interface Factory {
        /** @param hub not built yet */
        HubObserver observe(ServerLevel level, Hub hub, HubSettings settings);
    }

    /** What the server runs, for the result. */
    String platform();

    /** What holds turns of mobs, or null where none can be held. */
    @Nullable MobStalls stalls();

    /** Adds how the server uses the machine. */
    void describe(JsonObject environment);

    /** At the end of every tick, before anything else of the run. */
    void endTick();

    /** The measured time begins. */
    void begin();

    /** The measured time is over. */
    void end();

    /**
     * Adds what was counted in the measured time.
     *
     * @param result has {@code mobs}, {@code machines} and {@code generation}, with what is counted on every server
     */
    void report(JsonObject result);

    /**
     * Fails if the animals, the explorer's terrain or what only this server counts stood still in the measured time.
     */
    void checkWorked(JsonObject result);
}
