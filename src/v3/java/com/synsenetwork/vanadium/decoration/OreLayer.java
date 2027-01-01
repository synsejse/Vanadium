package com.synsenetwork.vanadium.decoration;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.List;

/**
 * The ores of one chunk, decided from its finished terrain and not placed yet. They are in no save: a chunk on the disk
 * has either vanilla's terrain without them or all of its features. Immutable.
 */
public final class OreLayer {
    private static final int SECTION_SHIFT = 12;
    private static final int COORDINATE_MASK = 15;

    record Replacement(BlockState before, BlockState after) {
    }

    /** Gets each change once, from the bottom up. The height is the block's, the rest is within the chunk. */
    @FunctionalInterface
    public interface ChangeVisitor {
        void visit(int localX, int y, int localZ, BlockState before, BlockState after);
    }

    private final int bottomY;

    /** Sorted. Each has its {@link #cell} in the upper half and the index of its replacement in the lower one. */
    private final long[] changes;
    private final List<Replacement> replacements;

    OreLayer(int bottomY, long[] changes, List<Replacement> replacements) {
        this.bottomY = bottomY;
        this.changes = changes;
        this.replacements = List.copyOf(replacements);
    }

    /** A block of the chunk, ordered by its section. */
    static int cell(int localX, int heightAboveBottom, int localZ) {
        return heightAboveBottom << 8 | localZ << 4 | localX;
    }

    static long change(int cell, int replacement) {
        return (long) cell << Integer.SIZE | replacement;
    }

    private static int cellOf(long change) {
        return (int) (change >>> Integer.SIZE);
    }

    private Replacement replacementOf(long change) {
        return this.replacements.get((int) change);
    }

    public int size() {
        return this.changes.length;
    }

    /**
     * Places the ores, except where a neighbour's features have put something else since the terrain was done. As with
     * vanilla's ores, no heights change. For the thread that decorates the chunk.
     */
    void placeIn(LevelChunkSection[] sections) {
        int index = 0;
        while (index < this.changes.length) {
            int sectionIndex = cellOf(this.changes[index]) >> SECTION_SHIFT;
            LevelChunkSection section = sections[sectionIndex];
            section.acquire();
            try {
                while (index < this.changes.length
                        && cellOf(this.changes[index]) >> SECTION_SHIFT == sectionIndex) {
                    this.placeIn(section, this.changes[index]);
                    index++;
                }
            } finally {
                section.release();
            }
        }
    }

    /** The caller has the section. */
    private void placeIn(LevelChunkSection section, long change) {
        int cell = cellOf(change);
        int localX = cell & COORDINATE_MASK;
        int localY = cell >> 8 & COORDINATE_MASK;
        int localZ = cell >> 4 & COORDINATE_MASK;
        Replacement replacement = this.replacementOf(change);
        if (section.getBlockState(localX, localY, localZ) == replacement.before) {
            section.setBlockState(localX, localY, localZ, replacement.after, false);
        }
    }

    /** Only for tests. */
    public void forEach(ChangeVisitor visitor) {
        for (long change : this.changes) {
            int cell = cellOf(change);
            Replacement replacement = this.replacementOf(change);
            visitor.visit(SectionPos.sectionRelative(cell), this.bottomY + (cell >> 8),
                    SectionPos.sectionRelative(cell >> 4), replacement.before, replacement.after);
        }
    }
}
