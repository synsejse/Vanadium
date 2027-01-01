package com.synsenetwork.vanadium.terrain;

import org.jspecify.annotations.Nullable;

/**
 * The terrain that a piece of work may read. It never loads anything. A plan that has to know what it read implements
 * this to note each section it hands out, and each one that is missing.
 */
@FunctionalInterface
public interface TerrainView {
    /**
     * The section at section coordinates, or {@code null} if it is not available. Above and below the world that is
     * {@link TerrainSection#air}: otherwise what falls out of the world waits for terrain that never comes.
     */
    @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ);
}
