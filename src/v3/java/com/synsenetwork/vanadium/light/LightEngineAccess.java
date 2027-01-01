package com.synsenetwork.vanadium.light;

import net.minecraft.world.level.LightLayer;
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

    /**
     * Any thread. Runs the action on the light thread, once the next batch has all the changes of empty sections that
     * vanilla was given for the chunk before this call. Those of other chunks, and later ones, don't count.
     *
     * @param chunk its packed position
     */
    void vanadium$afterSectionChanges(long chunk, Runnable action);

    /** Light thread, between two batches. In the next, vanilla looks at the block and repairs the light around it. */
    void vanadium$checkBlock(long block);

    /**
     * Light thread, between two batches. The light that vanilla works on, not to be changed, or null if it stores none
     * for the section.
     *
     * @param layer that of the sky only in a level that has one
     */
    @Nullable DataLayer vanadium$light(LightLayer layer, long section);

    /**
     * Light thread, between two batches, for a section whose light vanilla stores. The next batch publishes it and
     * tells the chunk, which then has to be saved and sent.
     *
     * @param light vanilla keeps it and writes to it
     */
    void vanadium$setLight(LightLayer layer, long section, DataLayer light);
}
