package com.synsenetwork.vanadium.light;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;

import java.util.Arrays;

/**
 * An immutable copy of how far down the sky shines at full strength in each block column of a chunk. Any thread. Equal
 * ones light the same blocks.
 */
public final class SkySources {
    private static final int COLUMNS = SectionPos.SECTION_SIZE * SectionPos.SECTION_SIZE;

    /** For a dimension without a sky: no block is a source. */
    public static final SkySources NONE = none();

    /**
     * The y of each column's lowest source, by z, then x. {@link Short#MIN_VALUE}, which is below every world, where
     * nothing stops the sky.
     */
    private final short[] lowest;

    private final int highestLowest;

    private SkySources(short[] lowest) {
        this.lowest = lowest;

        int highestLowest = Short.MIN_VALUE;
        for (short y : lowest) {
            highestLowest = Math.max(highestLowest, y);
        }
        this.highestLowest = highestLowest;
    }

    private static SkySources none() {
        short[] lowest = new short[COLUMNS];
        Arrays.fill(lowest, Short.MAX_VALUE);
        return new SkySources(lowest);
    }

    /** Copies the heights that vanilla keeps for a loaded chunk in a dimension with a sky. Server thread. */
    public static SkySources capture(ServerLevel level, LevelChunk chunk) {
        LightSection.checkCapture(level, chunk);
        return of(chunk.getSkyLightSources());
    }

    /** On the thread that owns {@code sources}. */
    static SkySources of(ChunkSkyLightSources sources) {
        short[] lowest = new short[COLUMNS];
        for (int z = 0; z < SectionPos.SECTION_SIZE; z++) {
            for (int x = 0; x < SectionPos.SECTION_SIZE; x++) {
                lowest[z * SectionPos.SECTION_SIZE + x] =
                        (short) Math.max(sources.getLowestSourceY(x, z), Short.MIN_VALUE);
            }
        }
        return new SkySources(lowest);
    }

    /**
     * The y of the lowest block that the sky lights at full strength; all above it are sources too.
     *
     * @param x 0 to 15 in the chunk
     * @param z 0 to 15 in the chunk
     */
    public int lowestSourceY(int x, int z) {
        return this.lowest[z * SectionPos.SECTION_SIZE + x];
    }

    /** From this y on, all blocks of the chunk are sources. */
    int highestLowestSourceY() {
        return this.highestLowest;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SkySources sources && Arrays.equals(this.lowest, sources.lowest);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(this.lowest);
    }
}
