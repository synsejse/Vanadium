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

    /** A page of nothing but {@code block}. */
    static TerrainPage uniform(TerrainBlock block) {
        return block.equals(TerrainBlock.AIR) ? AIR : new TerrainPage(new TerrainBlock[] {block}, null);
    }

    /**
     * @param blocks a block for each position. The page doesn't keep the array, but uses it up
     * @param shared a uniform page to return if all blocks are the one in it
     */
    static TerrainPage of(TerrainBlock[] blocks, TerrainPage shared) {
        TerrainBlock first = blocks[0];
        int position = 1;
        while (position < BLOCKS && blocks[position].equals(first)) {
            position++;
        }
        if (position == BLOCKS) {
            return first.equals(shared.block(0)) ? shared : uniform(first);
        }

        // Collects the palette at the array's start. It never gets ahead of the position that is read.
        byte[] indices = new byte[BLOCKS];
        int paletteSize = 1;
        for (; position < BLOCKS; position++) {
            TerrainBlock block = blocks[position];
            int index = 0;
            while (index < paletteSize && !blocks[index].equals(block)) {
                index++;
            }

            if (index == paletteSize) {
                blocks[paletteSize++] = block;
            }
            indices[position] = (byte) index;
        }
        return new TerrainPage(Arrays.copyOf(blocks, paletteSize), indices);
    }

    /** This page with another block at {@code position}. */
    TerrainPage with(int position, TerrainBlock block) {
        TerrainBlock[] blocks = new TerrainBlock[BLOCKS];
        for (int other = 0; other < BLOCKS; other++) {
            blocks[other] = this.block(other);
        }
        blocks[position] = block;
        return of(blocks, AIR);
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
