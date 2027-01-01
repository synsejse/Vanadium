package com.synsenetwork.vanadium.light;

import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Computes the light of one section from its sources, as vanilla's light engines would after all their updates. It
 * never starts from light that was there before, so what a removed lamp left behind can't keep itself alive.
 *
 * <p>Indirect light loses at least one level per block, so only sources up to {@value #REACH} steps away matter. That
 * bounds a call: at most 45,984 blocks lie that close to a section, and light leaves each of them once, from the
 * strongest to the weakest.
 *
 * <p>Keeps its buffers between calls: one per worker, used by one thread at a time.
 */
public final class LightSolver {
    /** How many blocks light gets from its source. */
    static final int REACH = LightMaterials.MAX_LEVEL - 1;

    /** The blocks around the solved section, along each axis: it and its neighbours. */
    private static final int SIZE = 3 * SectionPos.SECTION_SIZE;
    private static final int FIRST = SectionPos.SECTION_SIZE;
    private static final int LAST = FIRST + SectionPos.SECTION_MASK;

    /** The solved section's index among the 27, and its chunk's among the nine. */
    private static final int CENTER = 13;
    private static final int CENTER_COLUMN = 4;

    /** A cell is packed as y, z and x with six bits each. */
    private static final int AXIS_BITS = 6;
    private static final int AXIS_MASK = (1 << AXIS_BITS) - 1;

    /** To the neighbouring cell, by {@link Direction#ordinal}: down, up, north, south, west, east. */
    private static final int[] STEPS = {
            -(1 << 2 * AXIS_BITS), 1 << 2 * AXIS_BITS, -(1 << AXIS_BITS), 1 << AXIS_BITS, -1, 1
    };

    /** How many blocks a coordinate is away from the solved section. */
    private static final int[] DISTANCES = new int[SIZE];

    static {
        for (int coordinate = 0; coordinate < SIZE; coordinate++) {
            DISTANCES[coordinate] = Math.max(0, Math.max(FIRST - coordinate, coordinate - LAST));
        }
    }

    private final LightMaterials materials;

    /** By y, then z, then x. */
    private final @Nullable LightSection[] sections = new LightSection[27];

    /** By z, then x. */
    private final @Nullable SkySources[] columns = new SkySources[9];

    /** The y of each column's lowest sky source, 0 to {@link #SIZE}, by z, then x. */
    private final int[] lowestSources = new int[SIZE * SIZE];

    /** By cell. */
    private final byte[] levels = new byte[SIZE << 2 * AXIS_BITS];

    /** The cells that got each level. One that got a higher level since is skipped. */
    private final int[][] queues = new int[LightMaterials.MAX_LEVEL + 1][64];
    private final int[] queued = new int[LightMaterials.MAX_LEVEL + 1];

    public LightSolver(LightMaterials materials) {
        this.materials = materials;
    }

    /**
     * The light of blocks that shine, or {@code null} if an input is missing. Then {@code view} was asked for all that
     * are needed.
     */
    public @Nullable SectionLight solveBlock(LightView view, int sectionX, int sectionY, int sectionZ) {
        LightSection own = view.section(sectionX, sectionY, sectionZ);
        if (own != null && own.isDark()) {
            return SectionLight.uniform(0);
        }

        try {
            if (!this.readSections(view, own, sectionX, sectionY, sectionZ)) {
                return null;
            }
            this.reset();
            if (!this.seedEmitters()) {
                return SectionLight.uniform(0);
            }
            this.propagate();
            return this.crop();
        } finally {
            // Don't keep the terrain of a place that nobody looks at any more.
            Arrays.fill(this.sections, null);
        }
    }

    /**
     * The light of the sky before the time of day dims it, or {@code null} if an input is missing. Then {@code view}
     * was asked for all that are needed.
     */
    public @Nullable SectionLight solveSky(LightView view, int sectionX, int sectionY, int sectionZ) {
        SkySources ownColumn = view.sky(sectionX, sectionZ);
        int minY = SectionPos.sectionToBlockCoord(sectionY);
        if (ownColumn != null && ownColumn.highestLowestSourceY() <= minY) {
            return SectionLight.uniform(LightMaterials.MAX_LEVEL);
        }
        LightSection own = view.section(sectionX, sectionY, sectionZ);
        if (own != null && own.isDark()) {
            return SectionLight.uniform(0);
        }

        try {
            boolean complete = this.readColumns(view, ownColumn, sectionX, sectionZ);
            if (complete) {
                this.reset();
                if (!this.seedSky(minY - FIRST)) {
                    return SectionLight.uniform(0);
                }
            }
            if (!this.readSections(view, own, sectionX, sectionY, sectionZ) || !complete) {
                return null;
            }
            this.propagate();
            return this.crop();
        } finally {
            Arrays.fill(this.sections, null);
            Arrays.fill(this.columns, null);
        }
    }

    /** Returns whether all are there. Asks for the others also after one is missing. */
    private boolean readSections(LightView view, @Nullable LightSection own, int sectionX, int sectionY, int sectionZ) {
        boolean complete = true;
        for (int index = 0; index < this.sections.length; index++) {
            LightSection section = index == CENTER
                    ? own
                    : view.section(sectionX + index % 3 - 1, sectionY + index / 9 - 1, sectionZ + index / 3 % 3 - 1);
            this.sections[index] = section;
            complete &= section != null;
        }
        return complete;
    }

    /** As {@link #readSections}. */
    private boolean readColumns(LightView view, @Nullable SkySources own, int chunkX, int chunkZ) {
        boolean complete = true;
        for (int index = 0; index < this.columns.length; index++) {
            SkySources column = index == CENTER_COLUMN
                    ? own
                    : view.sky(chunkX + index % 3 - 1, chunkZ + index / 3 - 1);
            this.columns[index] = column;
            complete &= column != null;
        }
        return complete;
    }

    private void reset() {
        Arrays.fill(this.levels, (byte) 0);
        Arrays.fill(this.queued, 0);
    }

    /** Lights the blocks that shine as far as the section. Returns whether there are any. */
    private boolean seedEmitters() {
        boolean seeded = false;
        for (int index = 0; index < this.sections.length; index++) {
            LightSection section = this.sections[index];
            if (!section.isEmitting()) {
                continue;
            }

            int minX = index % 3 * SectionPos.SECTION_SIZE;
            int minY = index / 9 * SectionPos.SECTION_SIZE;
            int minZ = index / 3 % 3 * SectionPos.SECTION_SIZE;
            for (int block = 0; block < LightSection.BLOCKS; block++) {
                int emission = this.materials.emission(section.material(block));
                int cell = cell(minX + (block & 15), minY + (block >> 8), minZ + (block >> 4 & 15));
                if (emission > distance(cell)) {
                    this.raise(cell, emission);
                    seeded = true;
                }
            }
        }
        return seeded;
    }

    /**
     * Lights the blocks that the sky shines on, and queues those beside or above one that it doesn't. Returns whether
     * there are any of these: if not, no indirect light gets to the section.
     *
     * @param originY the block coordinate of the cells with y = 0
     */
    private boolean seedSky(int originY) {
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                SkySources column = this.columns[z / SectionPos.SECTION_SIZE * 3 + x / SectionPos.SECTION_SIZE];
                this.lowestSources[z * SIZE + x] =
                        Math.clamp(column.lowestSourceY(x & 15, z & 15) - originY, 0, SIZE);
            }
        }

        boolean seeded = false;
        for (int z = FIRST - REACH; z <= LAST + REACH; z++) {
            for (int x = FIRST - REACH; x <= LAST + REACH; x++) {
                int reachY = REACH - DISTANCES[x] - DISTANCES[z];
                if (reachY < 0) {
                    continue;
                }

                int column = z * SIZE + x;
                int lowest = this.lowestSources[column];
                int lowestBeside = Math.max(
                        Math.max(this.lowestSources[column - 1], this.lowestSources[column + 1]),
                        Math.max(this.lowestSources[column - SIZE], this.lowestSources[column + SIZE]));
                for (int y = Math.max(lowest, FIRST - reachY); y <= LAST + reachY; y++) {
                    int cell = cell(x, y, z);
                    if (y == lowest || y < lowestBeside) {
                        this.raise(cell, LightMaterials.MAX_LEVEL);
                        seeded = true;
                    } else {
                        this.levels[cell] = LightMaterials.MAX_LEVEL;
                    }
                }
            }
        }
        return seeded;
    }

    private void propagate() {
        for (int level = LightMaterials.MAX_LEVEL; level > 1; level--) {
            // Light only gets weaker, so nothing is added to this queue any more.
            int[] queue = this.queues[level];
            int count = this.queued[level];
            for (int i = 0; i < count; i++) {
                int cell = queue[i];
                if (this.levels[cell] == level) {
                    this.spread(cell, level);
                }
            }
        }
    }

    private void spread(int cell, int level) {
        int material = this.material(cell);
        for (int direction = 0; direction < STEPS.length; direction++) {
            int next = cell + STEPS[direction];
            // Most neighbours are as bright already, or too far away for their light to get to the section.
            if (level - 1 <= Math.max(this.levels[next], distance(next))) {
                continue;
            }

            int nextMaterial = this.material(next);
            int nextLevel = level - this.materials.loss(nextMaterial);
            if (nextLevel > Math.max(this.levels[next], distance(next))
                    && !this.materials.occludes(material, nextMaterial, direction)) {
                this.raise(next, nextLevel);
            }
        }
    }

    private void raise(int cell, int level) {
        this.levels[cell] = (byte) level;
        int count = this.queued[level]++;
        if (count == this.queues[level].length) {
            this.queues[level] = Arrays.copyOf(this.queues[level], count * 2);
        }
        this.queues[level][count] = cell;
    }

    private SectionLight crop() {
        byte[] cropped = new byte[LightSection.BLOCKS / 2];
        int index = 0;
        for (int y = FIRST; y <= LAST; y++) {
            for (int z = FIRST; z <= LAST; z++) {
                int cell = cell(FIRST, y, z);
                for (int x = 0; x < SectionPos.SECTION_SIZE; x += 2) {
                    cropped[index++] = (byte) (this.levels[cell + x] | this.levels[cell + x + 1] << 4);
                }
            }
        }
        return SectionLight.of(cropped);
    }

    private int material(int cell) {
        int x = cell & AXIS_MASK;
        int z = cell >> AXIS_BITS & AXIS_MASK;
        int y = cell >> 2 * AXIS_BITS;
        LightSection section = this.sections[((y >> 4) * 3 + (z >> 4)) * 3 + (x >> 4)];
        return section.material(LightSection.index(x & 15, y & 15, z & 15));
    }

    /** How many steps a cell is away from the solved section. */
    private static int distance(int cell) {
        return DISTANCES[cell & AXIS_MASK] + DISTANCES[cell >> AXIS_BITS & AXIS_MASK]
                + DISTANCES[cell >> 2 * AXIS_BITS];
    }

    private static int cell(int x, int y, int z) {
        return y << 2 * AXIS_BITS | z << AXIS_BITS | x;
    }
}
