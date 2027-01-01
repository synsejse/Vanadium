package com.synsenetwork.vanadium.terrain;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/** An immutable cube of 4×4×4 blocks: the part of a {@link TerrainSection} that an edit copies. Any thread. */
final class TerrainPage {
    static final int SIZE = 4;
    static final int BLOCKS = SIZE * SIZE * SIZE;
    static final TerrainPage AIR = new TerrainPage(new TerrainBlock[] {TerrainBlock.AIR}, null);

    /** The different blocks in it. */
    private final TerrainBlock[] palette;

    /** Each position's index in the palette, or {@code null} if all blocks are the same. */
    private final byte @Nullable [] indices;

    private final boolean collisionFree;
    private final boolean largeShapes;

    private TerrainPage(TerrainBlock[] palette, byte @Nullable [] indices) {
        this.palette = palette;
        this.indices = indices;

        boolean collisionFree = true;
        boolean largeShapes = false;
        for (TerrainBlock block : palette) {
            collisionFree &= block.isCollisionFree();
            largeShapes |= block.shape().isLarge();
        }
        this.collisionFree = collisionFree;
        this.largeShapes = largeShapes;
    }

    /** @param blocks a block for each position, which the page doesn't keep */
    static TerrainPage of(TerrainBlock[] blocks) {
        TerrainBlock[] palette = new TerrainBlock[BLOCKS];
        byte[] indices = new byte[BLOCKS];
        int paletteSize = 0;
        for (int position = 0; position < BLOCKS; position++) {
            int index = 0;
            while (index < paletteSize && !palette[index].equals(blocks[position])) {
                index++;
            }

            if (index == paletteSize) {
                palette[paletteSize++] = blocks[position];
            }
            indices[position] = (byte) index;
        }

        if (paletteSize > 1) {
            return new TerrainPage(Arrays.copyOf(palette, paletteSize), indices);
        }
        return palette[0].equals(TerrainBlock.AIR) ? AIR : new TerrainPage(new TerrainBlock[] {palette[0]}, null);
    }

    /** This page with another block at {@code position}. */
    TerrainPage with(int position, TerrainBlock block) {
        TerrainBlock[] blocks = new TerrainBlock[BLOCKS];
        for (int other = 0; other < BLOCKS; other++) {
            blocks[other] = this.block(other);
        }
        blocks[position] = block;
        return of(blocks);
    }

    TerrainBlock block(int position) {
        return this.palette[this.indices == null ? 0 : this.indices[position]];
    }

    /** Whether all its blocks are the same. */
    boolean isUniform() {
        return this.indices == null;
    }

    boolean isCollisionFree() {
        return this.collisionFree;
    }

    boolean hasLargeShapes() {
        return this.largeShapes;
    }

    /** A block's position in its page, from its block coordinates in any frame that is aligned to pages. */
    static int position(int x, int y, int z) {
        return (y & SIZE - 1) * SIZE * SIZE + (z & SIZE - 1) * SIZE + (x & SIZE - 1);
    }
}
