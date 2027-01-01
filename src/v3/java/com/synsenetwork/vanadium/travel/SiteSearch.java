package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.travel.PortalSite.Room;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

/**
 * Vanilla's choice of a place for a new Nether portal ({@code PortalForcer.createPortal}), made on a copy of the
 * terrain: the nearest one with room on both sides of the frame, or else the nearest with room for the frame, or else
 * one in the air or rock at the exit. Any thread.
 */
final class SiteSearch {
    /** Columns from the exit outwards, as x and z in turn. Of places that are equally near the first one counts. */
    private static final int[] SPIRAL = spiral();

    /** Vanilla's limits for a portal that gets a floor of its own. */
    private static final int MIN_FLOATING_Y = 70;
    private static final int ROOM_ABOVE = 9;

    /** From an opening's corner to the block above its frame. */
    private static final int FRAME_TOP = PortalSite.HEIGHT + 1;

    private final SiteTerrain terrain;
    private final BlockPos exit;
    private final Direction.Axis axis;
    private final Direction across;
    private final Direction aside;

    private SiteSearch(SiteTerrain terrain, BlockPos exit, Direction.Axis axis) {
        this.terrain = terrain;
        this.exit = exit;
        this.axis = axis;
        this.across = Direction.get(Direction.AxisDirection.POSITIVE, axis);
        this.aside = this.across.getClockWise();
    }

    private static int[] spiral() {
        int side = 2 * SiteTerrain.SEARCH_RADIUS + 1;
        int[] offsets = new int[2 * side * side];
        int next = 0;
        for (BlockPos column : BlockPos.spiralAround(BlockPos.ZERO, SiteTerrain.SEARCH_RADIUS, Direction.EAST,
                Direction.SOUTH)) {
            offsets[next++] = column.getX();
            offsets[next++] = column.getZ();
        }
        return offsets;
    }

    /**
     * @param terrain around this very exit
     * @param axis    the one that the opening has to stretch along
     * @return null if the world is too low for a portal
     */
    static @Nullable PortalSite find(SiteTerrain terrain, BlockPos exit, Direction.Axis axis) {
        return new SiteSearch(terrain, exit, axis).find();
    }

    private @Nullable PortalSite find() {
        SiteBounds bounds = this.terrain.bounds();
        BlockPos wide = null;
        BlockPos narrow = null;
        double wideDistance = Double.POSITIVE_INFINITY;
        double narrowDistance = Double.POSITIVE_INFINITY;
        for (int i = 0; i < SPIRAL.length; i += 2) {
            int x = this.exit.getX() + SPIRAL[i];
            int z = this.exit.getZ() + SPIRAL[i + 1];
            if (!bounds.contains(x, z)
                    || !bounds.contains(x + this.across.getStepX(), z + this.across.getStepZ())) {
                continue;
            }

            for (int y = Math.min(this.terrain.maxY(), this.terrain.top(x, z)); y >= this.terrain.minY(); y--) {
                if (this.terrain.isObstacle(x, y, z)) {
                    continue;
                }

                int ceiling = y;
                while (y > this.terrain.minY() && !this.terrain.isObstacle(x, y - 1, z)) {
                    y--;
                }
                int drop = ceiling - y;
                if (y + FRAME_TOP > this.terrain.maxY() || drop > 0 && drop < PortalSite.HEIGHT
                        || !this.hasRoom(x, y, z, 0)) {
                    continue;
                }

                BlockPos corner = new BlockPos(x, y, z);
                double distance = this.exit.distSqr(corner);
                if (distance < wideDistance && this.hasRoom(x, y, z, -1) && this.hasRoom(x, y, z, 1)) {
                    wide = corner;
                    wideDistance = distance;
                }
                if (distance < narrowDistance) {
                    narrow = corner;
                    narrowDistance = distance;
                }
            }
        }

        if (wide != null) {
            return new PortalSite(wide, this.axis, Room.WIDE);
        }
        return narrow != null ? new PortalSite(narrow, this.axis, Room.NARROW) : this.floating();
    }

    /** @param depth how many blocks the frame would stand to the side of the one with this corner */
    private boolean hasRoom(int cornerX, int cornerY, int cornerZ, int depth) {
        for (int width = -1; width <= PortalSite.WIDTH; width++) {
            int x = cornerX + this.across.getStepX() * width + this.aside.getStepX() * depth;
            int z = cornerZ + this.across.getStepZ() * width + this.aside.getStepZ() * depth;
            if (!this.terrain.isGround(x, cornerY - 1, z)) {
                return false;
            }
            for (int height = 0; height <= PortalSite.HEIGHT; height++) {
                if (this.terrain.isObstacle(x, cornerY + height, z)) {
                    return false;
                }
            }
        }
        return true;
    }

    private @Nullable PortalSite floating() {
        int lowest = Math.max(this.terrain.minY() + 1, MIN_FLOATING_Y);
        int highest = this.terrain.maxY() - ROOM_ABOVE;
        if (highest < lowest) {
            return null;
        }

        BlockPos corner = this.terrain.bounds().clamp(this.exit.getX() - this.across.getStepX(),
                Mth.clamp(this.exit.getY(), lowest, highest), this.exit.getZ() - this.across.getStepZ());
        return new PortalSite(corner, this.axis, Room.NONE);
    }
}
