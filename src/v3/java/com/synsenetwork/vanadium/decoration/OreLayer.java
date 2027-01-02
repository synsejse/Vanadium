package com.synsenetwork.vanadium.decoration;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.List;

/**
 * The ores of one chunk, decided from its finished terrain and not placed yet. They are in no save: a chunk on the disk
 * has either vanilla's terrain without them or all of its features. A block that ores of both steps want is the later
 * one's alone. Immutable.
 */
public final class OreLayer {
    private static final int SECTION_SHIFT = 12;
    private static final int COORDINATE_MASK = 15;

    record Replacement(BlockState before, BlockState after) {
    }

    /** Each step gives changes from the bottom up. Only the height is in world coordinates. */
    @FunctionalInterface
    public interface ChangeVisitor {
        void visit(int localX, int y, int localZ, BlockState before, BlockState after);
    }

    private final int bottomY;

    /**
     * Each has its {@link #cell} in the upper half and the index of its replacement in the lower one. Those of the
     * later step come last, and each of the two parts is sorted.
     */
    private final long[] changes;

    /** The index of the first change of the later step. */
    private final int laterStart;
    private final List<Replacement> replacements;

    OreLayer(int bottomY, long[] changes, int laterStart, List<Replacement> replacements) {
        this.bottomY = bottomY;
        this.changes = changes;
        this.laterStart = laterStart;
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

    boolean hasLaterOres() {
        return this.laterStart < this.changes.length;
    }

    /**
     * Places the ores of the first step, except where a neighbour's features have put something else since the terrain
     * was done. As with vanilla's ores, no heights change. For the thread that decorates the chunk.
     */
    void placeIn(LevelChunkSection[] sections) {
        this.placeIn(sections, 0, this.laterStart);
    }

    /** As {@link #placeIn}, for the ores of the later step. The chunk's own features may have put something, too. */
    void placeLaterIn(LevelChunkSection[] sections) {
        this.placeIn(sections, this.laterStart, this.changes.length);
    }

    /** @param end the index after the last change */
    private void placeIn(LevelChunkSection[] sections, int start, int end) {
        int index = start;
        while (index < end) {
            int sectionIndex = cellOf(this.changes[index]) >> SECTION_SHIFT;
            LevelChunkSection section = sections[sectionIndex];
            section.acquire();
            try {
                while (index < end && cellOf(this.changes[index]) >> SECTION_SHIFT == sectionIndex) {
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
