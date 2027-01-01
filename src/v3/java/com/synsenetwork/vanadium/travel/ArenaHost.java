package com.synsenetwork.vanadium.travel;

import net.minecraft.world.level.ChunkPos;

/** What a {@link DragonArena} needs from its level. An interface so that tests need none. Server thread. */
interface ArenaHost {
    /** Keeps the arena loaded. Calling it again changes nothing. */
    void hold();

    /** Takes the tickets of {@link #hold} back, if there are any. */
    void release();

    /** Whether vanilla has seen the tickets and still has them. No chunk that is loaded then goes away. */
    boolean isHeld();

    /**
     * Whether the chunk is there, as far as the fight needs it. Never waits for it.
     *
     * @param distance in chunks from the middle of the arena, along the longer axis
     */
    boolean isLoaded(ChunkPos chunk, int distance);

    /** Lets the fight tick although no player is in its level. Lasts a few seconds. */
    void keepLevelTicking();

    /** Waits for the middle chunks. Only when the server stops. */
    void loadCenters();

    /** Tells the admin that the fight has been waiting for a while, and which chunk is missing. */
    void reportMissing(ChunkPos chunk);

    /** Tells the admin that the exit portal couldn't be opened before the server stopped. */
    void reportUnfinished(RuntimeException failure);
}
