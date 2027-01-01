package com.synsenetwork.vanadium.light;

import org.jspecify.annotations.Nullable;

/**
 * The inputs that a {@link LightSolver} may read. It never loads anything and never waits. A plan that has to know what
 * it read implements this to note each input it hands out, and to ask for each one that is missing.
 */
public interface LightView {
    /**
     * The section at section coordinates, or {@code null} if it is not available. Above and below the world that is
     * {@link LightSection#AIR}, where light passes as it does in vanilla.
     */
    @Nullable LightSection section(int sectionX, int sectionY, int sectionZ);

    /**
     * Where the sky shines into a column, or {@code null} if that is not available. In a dimension without a sky it is
     * {@link SkySources#NONE} everywhere.
     */
    @Nullable SkySources sky(int chunkX, int chunkZ);
}
