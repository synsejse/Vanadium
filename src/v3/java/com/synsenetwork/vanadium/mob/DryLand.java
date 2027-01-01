package com.synsenetwork.vanadium.mob;

import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Answers for ordinary ground what vanilla finds out by comparing shapes: which block holds an entity, and whether any
 * that it touches does something to it. An answer is vanilla's, or there is none and vanilla has to be asked. It keeps
 * nothing between two questions, so a block that has changed counts at once. Server thread.
 */
final class DryLand {
    /** How far below an entity {@code Entity.checkSupportingBlock} looks for what holds it, in blocks. */
    private static final double SUPPORT_DEPTH = 1.0E-6;

    /** More than the tolerances with which vanilla compares shapes, in blocks. Less is vanilla's to decide. */
    private static final double CERTAIN_OVERLAP = 2.0E-7;

    /** Nearer to the edge of a block, another one may be as near to the entity as the one below its middle. */
    private static final double EDGE = 1.0E-5;

    /** {@code Entity.checkInsideBlocks} shrinks the box by this float. */
    private static final double DEFLATION = 1.0E-5F;

    /** More than the coordinates are rounded by, in blocks. */
    private static final double ROUNDING = 1.0E-6;

    /**
     * More than {@code BlockGetter.addCollisionsAlongTravel} leaves the way of the box by, in blocks: it moves a corner
     * by up to {@link #DEFLATION}, and takes the block beyond an edge that the corner only reaches.
     */
    private static final double TRAVEL_PADDING = 1.0E-4;

    /** How many blocks a movement may cross beyond the first, along an axis. Few do in one tick. */
    private static final int MAX_CROSSED = 3;

    /** In place of a block coordinate. */
    static final int UNKNOWN = Integer.MIN_VALUE;

    /** The world's blocks as they are at this moment. */
    @FunctionalInterface
    interface BlockSource {
        /** The block at block coordinates, or null if its chunk isn't loaded. */
        @Nullable BlockState block(int x, int y, int z);
    }

    private final BlockSource blocks;
    private final BlockResponses responses;

    /** With a source of their own, the answers can be tested without a level. */
    DryLand(BlockSource blocks, BlockResponses responses) {
        this.blocks = blocks;
        this.responses = responses;
    }

    /**
     * The y coordinate of the block that holds an entity at this position, in the column below its middle, or
     * {@link #UNKNOWN}. Of the blocks under an entity, vanilla takes the one whose middle is nearest to the position.
     * That is the one in this column if it holds the entity at all, whatever lies around it.
     */
    int supportY(Vec3 position) {
        int x = Mth.floor(position.x);
        int z = Mth.floor(position.z);
        if (!isInside(position.x - x) || !isInside(position.z - z)) {
            return UNKNOWN;
        }

        // Standing on top of a block, its feet are in the one above, which counts first if it holds the entity too.
        int feetY = Mth.floor(position.y);
        double overlap = this.overlap(x, feetY, z, position.y);
        if (overlap > CERTAIN_OVERLAP) {
            return feetY;
        }

        int belowY = Mth.floor(position.y - SUPPORT_DEPTH);
        boolean feetAreFree = overlap <= 0.0;
        if (!feetAreFree || belowY == feetY) {
            return UNKNOWN;
        }
        return this.overlap(x, belowY, z, position.y) > CERTAIN_OVERLAP ? belowY : UNKNOWN;
    }

    private static boolean isInside(double offset) {
        return offset >= EDGE && offset <= 1.0 - EDGE;
    }

    /** How much of what vanilla searches below {@code feet} is in the block, at most 0 if nothing, or NaN. */
    private double overlap(int x, int y, int z, double feet) {
        BlockState state = this.blocks.block(x, y, z);
        if (state == null) {
            return Double.NaN;
        }
        double top = y + (double) this.responses.top(Block.getId(state));
        return Math.min(top, feet) - Math.max(y, feet - SUPPORT_DEPTH);
    }

    /** Whether the block does nothing to an entity that steps on it. False if its chunk isn't loaded. */
    boolean ignoresStep(int x, int y, int z) {
        BlockState state = this.blocks.block(x, y, z);
        return state != null && this.responses.ignoresStep(Block.getId(state));
    }

    /**
     * Whether no block or fluid does anything to an entity of this size that moves straight from one position to the
     * other. It looks at every block that {@code Entity.checkInsideBlocks} would, and at some beside them if the
     * entity comes into another block. False if it can't tell.
     */
    boolean ignoresMovement(Vec3 from, Vec3 to, float width, float height) {
        // As EntityDimensions.makeBoundingBox has them.
        double half = width / 2.0F;
        double minX = Math.min(from.x, to.x) - half + DEFLATION;
        double minY = Math.min(from.y, to.y) + DEFLATION;
        double minZ = Math.min(from.z, to.z) - half + DEFLATION;
        double maxX = Math.max(from.x, to.x) + half - DEFLATION;
        double maxY = Math.max(from.y, to.y) + height - DEFLATION;
        double maxZ = Math.max(from.z, to.z) + half - DEFLATION;

        boolean staysInBlocks = staysInBlocks(minX, maxX, Math.abs(to.x - from.x))
                && staysInBlocks(minY, maxY, Math.abs(to.y - from.y))
                && staysInBlocks(minZ, maxZ, Math.abs(to.z - from.z));
        double padding = staysInBlocks ? 0.0 : TRAVEL_PADDING;
        int firstX = Mth.floor(minX - padding);
        int firstY = Mth.floor(minY - padding);
        int firstZ = Mth.floor(minZ - padding);
        int lastX = Mth.floor(maxX + padding);
        int lastY = Mth.floor(maxY + padding);
        int lastZ = Mth.floor(maxZ + padding);
        if (Math.max(lastX - firstX, Math.max(lastY - firstY, lastZ - firstZ)) > MAX_CROSSED) {
            return false;
        }

        for (int x = firstX; x <= lastX; x++) {
            for (int z = firstZ; z <= lastZ; z++) {
                for (int y = firstY; y <= lastY; y++) {
                    BlockState state = this.blocks.block(x, y, z);
                    if (state == null || !state.isAir() && !this.responses.ignoresTouch(Block.getId(state))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Whether both sides of a box stay in the same blocks along an axis, clear of their edges.
     *
     * @param min      the lowest coordinate of its lower side on the way
     * @param max      the highest coordinate of its upper side on the way
     * @param distance how far it moves, not negative
     */
    private static boolean staysInBlocks(double min, double max, double distance) {
        return Mth.floor(min - ROUNDING) == Mth.floor(min + distance + ROUNDING)
                && Mth.floor(max - distance - ROUNDING) == Mth.floor(max + ROUNDING);
    }
}
