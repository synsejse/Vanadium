package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.Set;

/**
 * Vanilla's {@code BiomeSource.findClosestBiome3d} in slices: the same places in the same order, in columns around the
 * origin, from the inside to the outside. It asks the world's noise and never a chunk. One thread at a time.
 */
final class BiomeScan {
    /** Vanilla's for {@code /locate biome}, in blocks. */
    static final int RADIUS = 6400;
    private static final int COLUMN_SPACING = 32;
    private static final int HEIGHT_SPACING = 64;

    private final BiomeResolver biomes;
    private final Set<Holder<Biome>> wanted;
    private final BlockPos origin;

    /** In blocks, in vanilla's order, and never empty. */
    private final int[] heights;

    /** From the origin, in steps of {@link #COLUMN_SPACING}. */
    private final Iterator<BlockPos.MutableBlockPos> columns;

    /** Of the current column, in blocks. */
    private int blockX;
    private int blockZ;

    /** In {@link #heights}, or its length before the next column. */
    private int nextHeight;
    private @Nullable Pair<BlockPos, Holder<Biome>> found;

    /**
     * @param biomes has caches, so it belongs to this scan alone
     * @param wanted immutable
     * @param minY   of the level, in blocks
     * @param maxY   of the level, in blocks
     * @param radius in blocks
     */
    BiomeScan(BiomeResolver biomes, Set<Holder<Biome>> wanted, BlockPos origin, int minY, int maxY, int radius) {
        this.biomes = biomes;
        this.wanted = wanted;
        this.origin = origin;
        this.heights = Mth.outFromOrigin(origin.getY(), minY + 1, maxY + 1, HEIGHT_SPACING).toArray();
        this.nextHeight = this.heights.length;
        this.columns = BlockPos.spiralAround(BlockPos.ZERO, Math.floorDiv(radius, COLUMN_SPACING),
                Direction.EAST, Direction.SOUTH).iterator();
    }

    BlockPos origin() {
        return this.origin;
    }

    /** Null until something is found. */
    @Nullable Pair<BlockPos, Holder<Biome>> found() {
        return this.found;
    }

    /**
     * Looks at so many places at most. Not to be called again once the scan is over.
     *
     * @return whether the scan is over
     */
    boolean advance(int samples) {
        for (int i = 0; i < samples; i++) {
            if (this.nextHeight == this.heights.length) {
                if (!this.columns.hasNext()) {
                    return true;
                }
                BlockPos column = this.columns.next();
                this.blockX = this.origin.getX() + column.getX() * COLUMN_SPACING;
                this.blockZ = this.origin.getZ() + column.getZ() * COLUMN_SPACING;
                this.nextHeight = 0;
            }

            int blockY = this.heights[this.nextHeight];
            this.nextHeight++;
            Holder<Biome> biome = this.biomes.getNoiseBiome(QuartPos.fromBlock(this.blockX),
                    QuartPos.fromBlock(blockY), QuartPos.fromBlock(this.blockZ));
            if (this.wanted.contains(biome)) {
                this.found = Pair.of(new BlockPos(this.blockX, blockY, this.blockZ), biome);
                return true;
            }
        }
        return false;
    }
}
