package com.synsenetwork.vanadium.light;

import net.minecraft.world.level.chunk.DataLayer;
import org.jspecify.annotations.Nullable;

/** What {@link LightTurns} needs of a level's vanilla light engine. */
public interface LightEngineAccess {
    /** Counts from the engine's first task on, and so also those from before the level's {@link LightTurns}. */
    VanillaLightWork vanadium$work();

    /** Null before the level's simulation starts. They stay once closed, until all they took is settled. */
    @Nullable LightTurns vanadium$lightTurns();

    /** Server thread. */
    void vanadium$setLightTurns(LightTurns turns);

    /** Server thread. Lets the light thread begin if there is something for it, and doesn't wait. */
    void vanadium$scheduleUpdate();

    /** Light thread, between two batches. In the next, vanilla looks at the block and repairs the light around it. */
    void vanadium$checkBlock(long block);

    /**
     * Light thread, between two batches. The block light that vanilla works on, not to be changed, or null if it stores
     * none for the section.
     */
    @Nullable DataLayer vanadium$blockLight(long section);

    /**
     * Light thread, between two batches, for a section whose light vanilla stores. The next batch publishes it and
     * tells the chunk, which then has to be saved and sent.
     *
     * @param light vanilla keeps it and writes to it
     */
    void vanadium$setBlockLight(long section, DataLayer light);
}
