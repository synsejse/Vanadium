package com.synsenetwork.vanadium.travel;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;

import java.util.function.Function;

/**
 * An immutable copy of what the search for a {@link PortalSite} needs to know of the blocks around an exit: two bits
 * for each. Any thread.
 */
final class SiteTerrain {
    /** How far from the exit vanilla looks for the corner of an opening, in blocks. */
    static final int SEARCH_RADIUS = 16;

    /** A frame reaches up to two blocks beyond that corner. */
    static final int RADIUS = SEARCH_RADIUS + 2;
    private static final int SIDE = 2 * RADIUS + 1;

    /** Collects the blocks for one copy. What isn't set is air. One thread's at a time. */
    static final class Builder {
        private final SiteTerrain terrain;
        private boolean built;

        /**
         * @param maxY   the highest block that a portal may take, and no block above it is asked for
         * @param bounds the border that a portal must lie in
         */
        Builder(BlockPos exit, int minY, int maxY, SiteBounds bounds) {
            this.terrain = new SiteTerrain(exit, minY, maxY, bounds);
        }

        void setBlock(int blockX, int blockY, int blockZ, BlockState state) {
            this.checkOpen();
            int index = this.terrain.index(blockX, blockY, blockZ);
            if (SiteTerrain.isObstacle(state)) {
                this.terrain.obstacles[index >> 6] |= 1L << index;
            }
            if (SiteTerrain.isGround(state)) {
                this.terrain.ground[index >> 6] |= 1L << index;
            }
        }

        /** @param blockY above the highest block that stops motion */
        void setTop(int blockX, int blockZ, int blockY) {
            this.checkOpen();
            this.terrain.tops[this.terrain.column(blockX, blockZ)] = blockY;
        }

        /** Nothing can be set any more. */
        SiteTerrain build() {
            this.built = true;
            return this.terrain;
        }

        private void checkOpen() {
            if (this.built) {
                throw new IllegalStateException("the copy is complete already");
            }
        }
    }

    private final int minX;
    private final int minY;
    private final int minZ;
    private final int maxY;
    private final SiteBounds bounds;

    /** A bit per block, by {@link #index}. */
    private final long[] obstacles;
    private final long[] ground;

    /** By {@link #column}. */
    private final int[] tops;

    private SiteTerrain(BlockPos exit, int minY, int maxY, SiteBounds bounds) {
        this.minX = exit.getX() - RADIUS;
        this.minY = minY;
        this.minZ = exit.getZ() - RADIUS;
        this.maxY = maxY;
        this.bounds = bounds;
        int words = Math.ceilDiv(SIDE * SIDE * (maxY - minY + 1), Long.SIZE);
        this.obstacles = new long[words];
        this.ground = new long[words];
        this.tops = new int[SIDE * SIDE];
    }

    /** Whether a portal can't take the block's place. */
    static boolean isObstacle(BlockState state) {
        return !state.canBeReplaced() || !state.getFluidState().isEmpty();
    }

    /** Whether a portal can stand on it. Vanilla asks the same. */
    @SuppressWarnings("deprecation")
    static boolean isGround(BlockState state) {
        return state.isSolid();
    }

    int minY() {
        return this.minY;
    }

    int maxY() {
        return this.maxY;
    }

    SiteBounds bounds() {
        return this.bounds;
    }

    /** At block coordinates at most {@link #RADIUS} from the exit. Below and above the copy is air, as in vanilla. */
    boolean isObstacle(int blockX, int blockY, int blockZ) {
        return this.isSet(this.obstacles, blockX, blockY, blockZ);
    }

    /** As for {@link #isObstacle(int, int, int)}. */
    boolean isGround(int blockX, int blockY, int blockZ) {
        return this.isSet(this.ground, blockX, blockY, blockZ);
    }

    /** The y above the highest block that stops motion, as in vanilla's heightmap. */
    int top(int blockX, int blockZ) {
        return this.tops[this.column(blockX, blockZ)];
    }

    /** Whether a portal with this corner lies within the copy, with both of its sides. */
    boolean covers(BlockPos corner) {
        return Math.abs(corner.getX() - this.minX - RADIUS) <= SEARCH_RADIUS
                && Math.abs(corner.getZ() - this.minZ - RADIUS) <= SEARCH_RADIUS;
    }

    /**
     * Whether the blocks that a portal there replaces, stands on or needs free still are as in the copy, as far as it
     * tells them apart. Takes a function so that tests need no level.
     *
     * @param site   one that the copy {@linkplain #covers covers}
     * @param blocks not to keep the position, which changes
     */
    boolean matches(PortalSite site, Function<BlockPos, BlockState> blocks) {
        Direction across = site.across();
        Direction aside = across.getClockWise();
        // A cleared place takes the blocks on both sides as well.
        int sides = site.room() == PortalSite.Room.NARROW ? 0 : 1;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int depth = -sides; depth <= sides; depth++) {
            for (int width = -1; width <= PortalSite.WIDTH; width++) {
                for (int height = -1; height <= PortalSite.HEIGHT; height++) {
                    pos.set(site.corner()).move(across, width).move(aside, depth).move(Direction.UP, height);
                    BlockState state = blocks.apply(pos);
                    if (isObstacle(state) != this.isObstacle(pos.getX(), pos.getY(), pos.getZ())
                            || isGround(state) != this.isGround(pos.getX(), pos.getY(), pos.getZ())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private boolean isSet(long[] bits, int blockX, int blockY, int blockZ) {
        if (blockY < this.minY || blockY > this.maxY) {
            return false;
        }
        int index = this.index(blockX, blockY, blockZ);
        return (bits[index >> 6] & 1L << index) != 0;
    }

    private int index(int blockX, int blockY, int blockZ) {
        if (blockY < this.minY || blockY > this.maxY) {
            throw new IndexOutOfBoundsException("no block at the height " + blockY);
        }
        return (blockY - this.minY) * SIDE * SIDE + this.column(blockX, blockZ);
    }

    private int column(int blockX, int blockZ) {
        int x = blockX - this.minX;
        int z = blockZ - this.minZ;
        if (x < 0 || x >= SIDE || z < 0 || z >= SIDE) {
            throw new IndexOutOfBoundsException("no column at " + blockX + " " + blockZ);
        }
        return z * SIDE + x;
    }
}
