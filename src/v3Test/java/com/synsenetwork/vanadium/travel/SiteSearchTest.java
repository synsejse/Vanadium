package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.travel.PortalSite.Room;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The places follow from {@code PortalForcer.createPortal}. The exit lies just below zero in its chunk and region. */
final class SiteSearchTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final int MIN_Y = 0;
    private static final int MAX_Y = 127;
    private static final int FLOOR_Y = 63;
    private static final BlockPos EXIT = new BlockPos(-1, FLOOR_Y + 1, -513);
    private static final SiteBounds WIDE_BORDER = new SiteBounds(-10_000, -10_000, 10_000, 10_000);

    private static SiteTerrain.Builder empty(int maxY, SiteBounds bounds) {
        return new SiteTerrain.Builder(EXIT, MIN_Y, maxY, bounds);
    }

    /** One layer of blocks between these offsets from the exit. */
    private static SiteTerrain.Builder floor(SiteTerrain.Builder terrain, BlockState state, int minX, int maxX,
                                             int minZ, int maxZ) {
        for (int x = EXIT.getX() + minX; x <= EXIT.getX() + maxX; x++) {
            for (int z = EXIT.getZ() + minZ; z <= EXIT.getZ() + maxZ; z++) {
                terrain.setBlock(x, FLOOR_Y, z, state);
                terrain.setTop(x, z, FLOOR_Y + 1);
            }
        }
        return terrain;
    }

    private static SiteTerrain.Builder ground(SiteBounds bounds) {
        int radius = SiteTerrain.RADIUS;
        return floor(empty(MAX_Y, bounds), Blocks.NETHERRACK.defaultBlockState(), -radius, radius, -radius, radius);
    }

    private static PortalSite find(SiteTerrain.Builder terrain, Direction.Axis axis) {
        return SiteSearch.find(terrain.build(), EXIT, axis);
    }

    @Test
    void openGroundHasRoomAtTheExit() {
        for (Direction.Axis axis : new Direction.Axis[]{Direction.Axis.X, Direction.Axis.Z}) {
            assertEquals(new PortalSite(EXIT, axis, Room.WIDE), find(ground(WIDE_BORDER), axis));
        }
    }

    @Test
    void aLedgeOnlyHasRoomAlongIt() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        assertEquals(new PortalSite(EXIT, Direction.Axis.X, Room.NARROW),
                find(floor(empty(MAX_Y, WIDE_BORDER), stone, -1, 2, 0, 0), Direction.Axis.X));
        assertEquals(new PortalSite(EXIT, Direction.Axis.Z, Room.NARROW),
                find(floor(empty(MAX_Y, WIDE_BORDER), stone, 0, 0, -1, 2), Direction.Axis.Z));
        assertEquals(Room.NONE,
                find(floor(empty(MAX_Y, WIDE_BORDER), stone, 0, 0, -1, 2), Direction.Axis.X).room());
    }

    @Test
    void roomOnBothSidesCountsMoreThanDistance() {
        SiteTerrain.Builder terrain = empty(MAX_Y, WIDE_BORDER);
        floor(terrain, Blocks.STONE.defaultBlockState(), -1, 2, 0, 0);
        floor(terrain, Blocks.STONE.defaultBlockState(), 9, 12, -1, 1);
        assertEquals(new PortalSite(EXIT.east(10), Direction.Axis.X, Room.WIDE), find(terrain, Direction.Axis.X));
    }

    @Test
    void aBlockInTheFrameMovesIt() {
        SiteTerrain.Builder terrain = ground(WIDE_BORDER);
        // In the highest row of the frame, where it is in the way of the exit itself and of the places to the west.
        terrain.setBlock(EXIT.getX() - 1, EXIT.getY() + PortalSite.HEIGHT, EXIT.getZ(),
                Blocks.STONE.defaultBlockState());
        PortalSite site = find(terrain, Direction.Axis.X);
        assertEquals(Room.WIDE, site.room());
        assertEquals(EXIT.east(), site.corner());
    }

    @Test
    void grassIsNoObstacleButLiquidsAre() {
        SiteTerrain.Builder grown = ground(WIDE_BORDER);
        grown.setBlock(EXIT.getX(), EXIT.getY(), EXIT.getZ(), Blocks.SHORT_GRASS.defaultBlockState());
        assertEquals(EXIT, find(grown, Direction.Axis.X).corner());

        int radius = SiteTerrain.RADIUS;
        SiteTerrain.Builder lake = floor(empty(MAX_Y, WIDE_BORDER), Blocks.LAVA.defaultBlockState(), -radius, radius,
                -radius, radius);
        assertEquals(Room.NONE, find(lake, Direction.Axis.X).room());
    }

    @Test
    void theOpeningStaysWithinTheBorder() {
        SiteBounds bounds = new SiteBounds(EXIT.getX() + 3, -10_000, 10_000, 10_000);
        assertEquals(EXIT.east(3), find(ground(bounds), Direction.Axis.X).corner());

        // Both blocks of its width, so that the last column isn't enough.
        SiteBounds other = new SiteBounds(-10_000, -10_000, EXIT.getX() + 1, 10_000);
        assertEquals(EXIT.west(), find(ground(other), Direction.Axis.X).corner());
    }

    @Test
    void withoutGroundAPlaceIsCleared() {
        assertEquals(new PortalSite(new BlockPos(EXIT.getX() - 1, 70, EXIT.getZ()), Direction.Axis.X, Room.NONE),
                find(empty(MAX_Y, WIDE_BORDER), Direction.Axis.X));

        SiteBounds bounds = new SiteBounds(EXIT.getX(), -10_000, 10_000, 10_000);
        assertEquals(new BlockPos(EXIT.getX(), 70, EXIT.getZ()),
                find(empty(MAX_Y, bounds), Direction.Axis.X).corner());
    }

    /** As a border does that shrinks from or to somewhere far away. */
    @Test
    void aBorderThatMovesElsewhereLeavesThePlaceAllowed() {
        PortalSite wide = new PortalSite(EXIT, Direction.Axis.X, Room.WIDE);
        PortalSite cleared = new PortalSite(EXIT.west(), Direction.Axis.X, Room.NONE);
        for (PortalSite site : new PortalSite[]{wide, cleared}) {
            assertTrue(site.isAllowed(WIDE_BORDER));
            assertTrue(site.isAllowed(new SiteBounds(-9_000.5, -9_000.5, 9_000.5, 9_000.5)));
            assertFalse(site.isAllowed(new SiteBounds(EXIT.getX() + 1, -10_000, 10_000, 10_000)));
        }

        // The last column of the opening is beyond it.
        assertFalse(wide.isAllowed(new SiteBounds(-10_000, -10_000, EXIT.getX() + 1, 10_000)));
        assertTrue(new PortalSite(EXIT, Direction.Axis.Z, Room.WIDE)
                .isAllowed(new SiteBounds(-10_000, -10_000, EXIT.getX() + 1, 10_000)));
    }

    @Test
    void aClearedPlaceStaysInTheCopyWhileTheBorderReachesTheExit() {
        for (int edge = 0; edge <= 2 * SiteTerrain.SEARCH_RADIUS; edge++) {
            // Between two blocks, as a border that moves.
            double offset = edge + 0.5;
            SiteBounds[] borders = {new SiteBounds(EXIT.getX() + offset, -10_000, 10_000, 10_000),
                    new SiteBounds(-10_000, -10_000, EXIT.getX() - offset, 10_000),
                    new SiteBounds(-10_000, EXIT.getZ() + offset, 10_000, 10_000),
                    new SiteBounds(-10_000, -10_000, 10_000, EXIT.getZ() - offset)};
            for (SiteBounds border : borders) {
                SiteTerrain terrain = empty(MAX_Y, border).build();
                PortalSite site = SiteSearch.find(terrain, EXIT, Direction.Axis.X);
                assertEquals(Room.NONE, site.room());
                assertTrue(site.isAllowed(border));
                assertTrue(!border.reaches(EXIT) || terrain.covers(site.corner()), () -> border + " led to " + site);
            }
        }
        assertTrue(WIDE_BORDER.reaches(EXIT));

        SiteBounds far = new SiteBounds(EXIT.getX() + 500, -10_000, 10_000, 10_000);
        assertFalse(far.reaches(EXIT));
        SiteTerrain terrain = empty(MAX_Y, far).build();
        assertFalse(terrain.covers(SiteSearch.find(terrain, EXIT, Direction.Axis.X).corner()));
    }

    @Test
    void aBlockInAClearedPlaceIsNoticedOnBothSides() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        SiteTerrain terrain = empty(MAX_Y, WIDE_BORDER).build();
        PortalSite site = SiteSearch.find(terrain, EXIT, Direction.Axis.X);
        assertEquals(Room.NONE, site.room());
        assertTrue(terrain.matches(site, _ -> air));
        for (int depth = -1; depth <= 1; depth++) {
            BlockPos placed = site.corner().south(depth);
            assertFalse(terrain.matches(site, pos -> pos.equals(placed) ? stone : air));
        }
        BlockPos outside = site.corner().south(2);
        assertTrue(terrain.matches(site, pos -> pos.equals(outside) ? stone : air));
    }

    @Test
    void aNarrowPlaceOnlyNeedsItsFrameUnchanged() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        SiteTerrain terrain = floor(empty(MAX_Y, WIDE_BORDER), stone, -1, 2, 0, 0).build();
        PortalSite site = SiteSearch.find(terrain, EXIT, Direction.Axis.X);
        assertEquals(Room.NARROW, site.room());

        BlockPos beside = EXIT.south();
        assertTrue(terrain.matches(site, pos -> pos.getY() == FLOOR_Y || pos.equals(beside) ? stone : air));
        BlockPos missing = EXIT.below();
        assertFalse(terrain.matches(site, pos -> pos.getY() == FLOOR_Y && !pos.equals(missing) ? stone : air));
    }

    @Test
    void aLowWorldHasNoPlace() {
        assertNull(SiteSearch.find(empty(78, WIDE_BORDER).build(), EXIT, Direction.Axis.X));
    }

    @Test
    void aCopyDoesNotChangeOnceItIsBuilt() {
        SiteTerrain.Builder terrain = ground(WIDE_BORDER);
        terrain.build();
        assertThrows(IllegalStateException.class, () -> terrain.setTop(EXIT.getX(), EXIT.getZ(), 0));
    }
}
