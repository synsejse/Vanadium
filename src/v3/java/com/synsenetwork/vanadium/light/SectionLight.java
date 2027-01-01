package com.synsenetwork.vanadium.light;

import net.minecraft.world.level.chunk.DataLayer;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/** The immutable light of one kind, block or sky, in a section of 16×16×16 blocks. Any thread. */
public final class SectionLight {
    private static final SectionLight[] UNIFORM = new SectionLight[LightMaterials.MAX_LEVEL + 1];

    static {
        for (int level = 0; level < UNIFORM.length; level++) {
            UNIFORM[level] = new SectionLight(level, null);
        }
    }

    /** The level of all blocks if there are no {@code levels}. */
    private final int uniform;

    /** Four bits per block in vanilla's order, or {@code null} if all levels are the same. */
    private final byte @Nullable [] levels;

    private SectionLight(int uniform, byte @Nullable [] levels) {
        this.uniform = uniform;
        this.levels = levels;
    }

    /** The same level everywhere. */
    static SectionLight uniform(int level) {
        return UNIFORM[level];
    }

    /** @param levels in the layout of {@link DataLayer#getData}; the section keeps them */
    static SectionLight of(byte[] levels) {
        byte first = levels[0];
        if ((first & 15) != (first >> 4 & 15)) {
            return new SectionLight(0, levels);
        }
        for (byte pair : levels) {
            if (pair != first) {
                return new SectionLight(0, levels);
            }
        }
        return uniform(first & 15);
    }

    /** The level of a block at coordinates of 0 to 15 in the section. */
    public int level(int x, int y, int z) {
        if (this.levels == null) {
            return this.uniform;
        }
        int index = LightSection.index(x, y, z);
        return this.levels[index >> 1] >> 4 * (index & 1) & 15;
    }

    /** A copy that vanilla may keep and write to. */
    public DataLayer toDataLayer() {
        return this.levels == null ? new DataLayer(this.uniform) : new DataLayer(this.levels.clone());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SectionLight light && this.uniform == light.uniform
                && Arrays.equals(this.levels, light.levels);
    }

    @Override
    public int hashCode() {
        return 31 * this.uniform + Arrays.hashCode(this.levels);
    }
}
