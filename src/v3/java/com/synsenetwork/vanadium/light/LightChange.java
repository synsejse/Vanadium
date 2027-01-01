package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;

/**
 * Blocks above each other of which one changed, or became or ceased to be a source of sky light. Any thread.
 *
 * <p>For block light that is the changed block. For sky light it also reaches over the column's lowest source before
 * and after the change: a hole in a roof lights the whole shaft below it.
 *
 * @param minY the lowest of the blocks, which may lie below the world
 * @param maxY the highest of the blocks
 */
public record LightChange(int blockX, int blockZ, int minY, int maxY) {
    public LightChange {
        if (minY > maxY) {
            throw new IllegalArgumentException("The lowest block " + minY + " is above the highest " + maxY);
        }
    }

    /** Both changes in one. They are in the same column of blocks. */
    LightChange joined(LightChange other) {
        if (this.blockX != other.blockX || this.blockZ != other.blockZ) {
            throw new IllegalArgumentException(this + " and " + other + " are in different columns");
        }
        return new LightChange(this.blockX, this.blockZ, Math.min(this.minY, other.minY),
                Math.max(this.maxY, other.maxY));
    }

    /**
     * Adds the packed positions of all sections whose light the change can reach. That includes sections of chunks that
     * aren't loaded.
     *
     * @param minSectionY the lowest section that has light, one below the world's
     * @param maxSectionY the highest section that has light, one above the world's
     */
    public void addAffected(LongSet sections, int minSectionY, int maxSectionY) {
        int reach = LightSolver.REACH;
        int firstY = Math.max(SectionPos.blockToSectionCoord(this.minY - reach), minSectionY);
        int lastY = Math.min(SectionPos.blockToSectionCoord(this.maxY + reach), maxSectionY);
        int lastX = SectionPos.blockToSectionCoord(this.blockX + reach);
        int lastZ = SectionPos.blockToSectionCoord(this.blockZ + reach);
        for (int x = SectionPos.blockToSectionCoord(this.blockX - reach); x <= lastX; x++) {
            int distanceX = distance(x, this.blockX, this.blockX);
            for (int z = SectionPos.blockToSectionCoord(this.blockZ - reach); z <= lastZ; z++) {
                int distanceZ = distance(z, this.blockZ, this.blockZ);
                for (int y = firstY; y <= lastY; y++) {
                    if (distanceX + distanceZ + distance(y, this.minY, this.maxY) <= reach) {
                        sections.add(SectionPos.asLong(x, y, z));
                    }
                }
            }
        }
    }

    /** How many blocks lie between a section and a range of block coordinates along one axis. */
    private static int distance(int section, int min, int max) {
        int sectionMin = SectionPos.sectionToBlockCoord(section);
        int sectionMax = sectionMin + SectionPos.SECTION_MASK;
        return Math.max(0, Math.max(sectionMin - max, min - sectionMax));
    }
}
