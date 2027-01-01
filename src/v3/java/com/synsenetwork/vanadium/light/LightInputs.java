package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.longs.LongSet;
import org.jspecify.annotations.Nullable;

/**
 * Where the host gets a level's blocks as light sees them. Apart from {@link LoadedLightInputs}, so that
 * {@link LightTurns} can be tested without a world. Server thread.
 */
interface LightInputs {
    /** Whether all of these chunks are loaded and have had their light. Loads none. */
    boolean areLit(LongSet chunks);

    /** The section of a loaded chunk as it is, or null if nobody has copied it since its light could have changed. */
    @Nullable LightSection known(int sectionX, int sectionY, int sectionZ);

    /** Copies the section of a loaded chunk, which is then known. */
    LightSection copy(int sectionX, int sectionY, int sectionZ);
}
