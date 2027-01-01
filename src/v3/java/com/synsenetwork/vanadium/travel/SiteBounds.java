package com.synsenetwork.vanadium.travel;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.border.WorldBorder;

/** A world border as it was at one moment, in blocks. Any thread. */
record SiteBounds(double minX, double minZ, double maxX, double maxZ) {
    /** Vanilla's: what is clamped to the border stays inside of it by so much. */
    private static final double EDGE = 1.0E-5F;

    /** Server thread. */
    static SiteBounds of(WorldBorder border) {
        return new SiteBounds(border.getMinX(), border.getMinZ(), border.getMaxX(), border.getMaxZ());
    }

    boolean contains(int blockX, int blockZ) {
        return blockX >= this.minX && blockX < this.maxX && blockZ >= this.minZ && blockZ < this.maxZ;
    }

    /**
     * Whether a place near the exit can still be within the border. If not, {@link #clamp} leads out of the copy and
     * the chunks around the exit.
     */
    boolean reaches(BlockPos exit) {
        BlockPos inside = this.clamp(exit.getX(), exit.getY(), exit.getZ());
        // One less, because the corner of a cleared place is beside the exit.
        return Math.abs(inside.getX() - exit.getX()) < SiteTerrain.SEARCH_RADIUS
                && Math.abs(inside.getZ() - exit.getZ()) < SiteTerrain.SEARCH_RADIUS;
    }

    BlockPos clamp(int blockX, int blockY, int blockZ) {
        return new BlockPos(Mth.floor(Mth.clamp((double) blockX, this.minX, this.maxX - EDGE)), blockY,
                Mth.floor(Mth.clamp((double) blockZ, this.minZ, this.maxZ - EDGE)));
    }
}
