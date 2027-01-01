package com.synsenetwork.vanadium.poi;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WalkRouteTest {
    private static final BlockPos TARGET = new BlockPos(3, 0, 0);

    private final Path path = path();
    private final WalkRoute route = new WalkRoute(this.path, TARGET);

    private static Path path() {
        List<Node> places = new ArrayList<>();
        for (int x = 0; x <= TARGET.getX(); x++) {
            places.add(new Node(x, 0, 0));
        }
        return new Path(places, TARGET, true);
    }

    /** Vanilla has to search again for any other path, also for one through the same places. */
    @Test
    void routeOnlyTakesChangesOfItsOwnPath() {
        assertFalse(this.route.noteChange(null));
        assertFalse(this.route.noteChange(path()));
        assertFalse(this.route.isCheckDue(100), "a change of another path counts");

        assertTrue(this.route.noteChange(this.path));
        assertTrue(this.route.isCheckDue(100));
    }

    @Test
    void checksKeepTheirDistance() {
        this.route.noteChange(this.path);
        this.route.noteCheck(100, true);
        assertFalse(this.route.isCheckDue(1000), "nothing has changed since the check");

        this.route.noteChange(this.path);
        assertFalse(this.route.isCheckDue(119));
        assertTrue(this.route.isCheckDue(120));

        this.route.noteCheck(120, false);
        assertFalse(this.route.isCheckDue(139));
        assertTrue(this.route.isCheckDue(140), "a check that couldn't tell was the last one");
    }

    @Test
    void remainingPlacesBeginWhereTheVillagerComesFrom() {
        assertArrayEquals(places(0, 1, 2, 3), this.route.remaining());
        this.path.setNextNodeIndex(3);
        assertArrayEquals(places(2, 3), this.route.remaining());
    }

    private static long[] places(int... blocksX) {
        long[] places = new long[blocksX.length];
        for (int i = 0; i < places.length; i++) {
            places[i] = BlockPos.asLong(blocksX[i], 0, 0);
        }
        return places;
    }
}
