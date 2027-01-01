package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Strolls that can't go straight, with the whole motion of a body. */
final class MobNavigationTest {
    private static final double STANDING_Y = -0.08 * 0.98F;
    /** More than any stroll takes. */
    private static final int MAX_TURNS = 1000;
    /** A way ends one block before the target at most, and the body a little before the middle of a block. */
    private static final double REACHED_DISTANCE = 1.5;

    private final FlatTerrain terrain = new FlatTerrain();
    private final MobMotion motion = new MobMotion(FlatTerrain.GROUND);
    private HostInput input = FlatTerrain.idle(Vec3.ZERO);

    @Test
    void aStrollerWalksAroundAWall() {
        this.putWall(-4, 3);
        MobBody body = this.finish(walking(-0.5, -8.5));
        assertReached(body, -8.5);
    }

    @Test
    void aStrollerWalksAroundWaterInTheGround() {
        for (int z = -4; z <= 4; z++) {
            this.terrain.put(3, -1, z, FlatTerrain.WATER);
        }
        assertReached(this.finish(walking(0.5, 8.5)), 8.5);
    }

    /** As with fire or a berry bush, the body must not come into it where it turns. */
    @Test
    void aStrollerKeepsAwayFromWhatItMustNotTouch() {
        for (int z = -2; z <= 2; z++) {
            this.terrain.put(3, 0, z, FlatTerrain.WATER);
        }
        assertReached(this.finish(walking(0.5, 8.5)), 8.5);
    }

    /** The only way over the wall, which is as wide as the range, is where it has one block instead of two. */
    @Test
    void aStrollerClimbsWhereTheWayLeadsUp() {
        this.putWall(3, 16);
        for (int z = 3; z <= 6; z++) {
            this.terrain.put(3, 1, z, TerrainBlock.AIR);
        }

        double highest = 0.0;
        MobBody body = walking(0.5, 8.5);
        for (int turn = 0; turn < MAX_TURNS && body.intent().isWalking(); turn++) {
            body = this.advance(body, this.terrain);
            highest = Math.max(highest, body.pose().position().y);
        }
        assertReached(body, 8.5);
        assertTrue(highest >= 1.0);
    }

    @Test
    void aStrollerInAPenGivesUp() {
        this.putPen(3);
        MobBody body = this.finish(walking(0.5, 8.5));
        assertFalse(body.intent().isWalking());
        assertNull(body.intent().route());
        assertTrue(body.pose().position().x < 3.0);
    }

    @Test
    void aSearchIsBoundedInEachTurnAndAltogether() {
        this.putPen(12);
        MobBody body = walking(0.5, 14.5);
        int visits = 0;
        int slices = 0;
        for (int turn = 0; turn < MAX_TURNS && body.intent().isWalking(); turn++) {
            body = this.advance(body, this.terrain);
            if (body.intent().route() instanceof MobRoute.Search search) {
                assertTrue(search.visits() > visits);
                assertTrue(search.visits() - visits <= PathSearch.VISITS_PER_SLICE);
                assertTrue(search.visits() <= PathSearch.MAX_VISITS);
                visits = search.visits();
                slices++;
            }
        }

        assertFalse(body.intent().isWalking());
        assertTrue(slices > 1, "the search was over at once");
    }

    /** A body that waits for terrain keeps what it has found, and can be pushed. */
    @Test
    void aSearchWaitsForMissingTerrain() {
        this.input = new HostInput(Vec3.ZERO, true, null, 16.0, 0.0);
        this.putWall(14, 3);
        TerrainView partly = (x, y, z) -> x == 1 ? null : this.terrain.section(x, y, z);
        MobBody body = this.untilItWaits(walking(12.5, 20.5), partly);

        Vec3 push = new Vec3(0.0, 0.0, 0.1);
        this.input = new HostInput(push, true, null, 16.0, 0.0);
        MobBody pushed = this.advance(body, partly);
        assertSame(body.intent().route(), pushed.intent().route());
        assertEquals(push, pushed.impulse());
        assertTrue(pushed.pose().position().z > body.pose().position().z + 0.09);

        assertReached(this.finish(pushed), 20.5);
    }

    @Test
    void aSearchDoesNotWaitForever() {
        this.input = new HostInput(Vec3.ZERO, true, null, 16.0, 0.0);
        this.putWall(14, 3);
        TerrainView partly = (x, y, z) -> x == 1 ? null : this.terrain.section(x, y, z);
        MobBody body = this.untilItWaits(walking(12.5, 20.5), partly);
        for (int turn = 0; turn < 50; turn++) {
            body = this.advance(body, partly);
        }

        assertFalse(body.intent().isWalking());
        assertNull(body.intent().route());
    }

    @Test
    void anEditOnTheWayMakesTheBodyLookForAnother() {
        this.putWall(3, 3);
        MobBody body = this.untilItHasAPath(walking(0.5, 8.5));
        assertEquals(1, body.intent().searches());

        MobRoute.Path path = (MobRoute.Path) body.intent().route();
        assertNotNull(path);
        Vec3 blocked = path.points().get(path.points().size() / 2);
        int blockX = Mth.floor(blocked.x);
        int blockZ = Mth.floor(blocked.z);
        this.terrain.put(blockX, 0, blockZ, FlatTerrain.STONE);
        this.terrain.put(blockX, 1, blockZ, FlatTerrain.STONE);

        int searches = 0;
        for (int turn = 0; turn < MAX_TURNS && body.intent().isWalking(); turn++) {
            body = this.advance(body, this.terrain);
            searches = Math.max(searches, body.intent().searches());
        }
        assertEquals(2, searches);
        assertReached(body, 8.5);
    }

    /** As after a teleport: nothing of the old way may move the body at its new place. */
    @Test
    void aMovedBodyForgetsItsWay() {
        this.putWall(3, 3);
        MobBody body = this.untilItHasAPath(walking(0.5, 8.5));
        Vec3 elsewhere = new Vec3(-9.5, 0.0, -9.5);
        MobPose pose = new MobPose(elsewhere, new Vec3(0.0, STANDING_Y, 0.0), 0.0F, 0.0F, 0.0F, true, false, 0.0);
        body = body.movedTo(pose, Vec3.ZERO);
        assertNull(body.intent().route());

        for (int turn = 0; turn < 10; turn++) {
            body = this.advance(body, this.terrain);
        }
        assertEquals(elsewhere.x, body.pose().position().x);
        assertEquals(elsewhere.z, body.pose().position().z);
    }

    /** A turn whose plan fails is done again, by any worker and after any other body. */
    @Test
    void aRepeatedTurnFindsTheSameWay() {
        // Wide enough that the search takes several turns.
        this.putWall(3, 6);
        MobMotion other = new MobMotion(FlatTerrain.GROUND);
        MobBody body = walking(0.5, 8.5);
        boolean searched = false;
        boolean followed = false;
        for (int turn = 0; turn < MAX_TURNS && body.intent().isWalking(); turn++) {
            long slot = body.lastTurn() + 1;
            assertNotNull(this.motion.advance(body, this.input, this.terrain, slot, Vec3.ZERO));
            assertNotNull(this.motion.advance(walking(-5.5, 2.5), this.input, this.terrain, 1, Vec3.ZERO));
            MobBody repeated = this.motion.advance(body, this.input, this.terrain, slot, Vec3.ZERO);
            MobBody next = other.advance(body, this.input, this.terrain, slot, Vec3.ZERO);
            assertNotNull(repeated);
            assertNotNull(next);

            assertEquals(next.pose(), repeated.pose());
            if (next.intent().route() instanceof MobRoute.Search search) {
                MobRoute.Search again = (MobRoute.Search) repeated.intent().route();
                assertNotNull(again);
                assertEquals(search.visits(), again.visits());
                searched = true;
            } else {
                assertEquals(next, repeated);
                followed |= next.intent().route() != null;
            }
            body = next;
        }

        assertTrue(searched && followed);
        assertReached(body, 8.5);
    }

    private void putWall(int blockX, int halfWidth) {
        for (int z = -halfWidth; z <= halfWidth; z++) {
            this.terrain.put(blockX, 0, z, FlatTerrain.STONE);
            this.terrain.put(blockX, 1, z, FlatTerrain.STONE);
        }
    }

    private void putPen(int halfWidth) {
        this.putWall(-halfWidth, halfWidth);
        this.putWall(halfWidth, halfWidth);
        for (int x = -halfWidth; x <= halfWidth; x++) {
            for (int y = 0; y <= 1; y++) {
                this.terrain.put(x, y, -halfWidth, FlatTerrain.STONE);
                this.terrain.put(x, y, halfWidth, FlatTerrain.STONE);
            }
        }
    }

    /** Until the stroll ends. */
    private MobBody finish(MobBody body) {
        for (int turn = 0; turn < MAX_TURNS && body.intent().isWalking(); turn++) {
            body = this.advance(body, this.terrain);
        }
        assertFalse(body.intent().isWalking(), "the stroll doesn't end");
        return body;
    }

    private MobBody untilItHasAPath(MobBody body) {
        for (int turn = 0; turn < MAX_TURNS && !(body.intent().route() instanceof MobRoute.Path); turn++) {
            body = this.advance(body, this.terrain);
        }
        assertTrue(body.intent().route() instanceof MobRoute.Path, "it found no way");
        return body;
    }

    /** Until a search got no further in a turn. */
    private MobBody untilItWaits(MobBody body, TerrainView view) {
        for (int turn = 0; turn < MAX_TURNS; turn++) {
            MobBody next = this.advance(body, view);
            if (next.intent().route() instanceof MobRoute.Search && next.intent().route() == body.intent().route()) {
                return next;
            }
            body = next;
        }
        throw new AssertionError("no search waited");
    }

    private MobBody advance(MobBody body, TerrainView view) {
        MobBody next = this.motion.advance(body, this.input, view, body.lastTurn() + 1, Vec3.ZERO);
        assertNotNull(next);
        assertFalse(next.handedBack(), () -> "handed back at " + next.pose().position());
        return next;
    }

    private static void assertReached(MobBody body, double targetX) {
        Vec3 position = body.pose().position();
        assertTrue(Math.abs(position.x - targetX) < REACHED_DISTANCE && Math.abs(position.z - 0.5) < REACHED_DISTANCE,
                () -> "it ended at " + position);
    }

    private static MobBody walking(double x, double targetX) {
        MobBody body = FlatTerrain.body(new Vec3(x, 0.0, 0.5), new Vec3(0.0, STANDING_Y, 0.0), true);
        MobIntent intent = MobIntent.none(1).walkTo(targetX, 0.5, MobNavigation.MAX_WALK_TURNS);
        return new MobBody(body.traits(), body.pose(), intent, body.impulse(), 0, 0.0, 0, false);
    }
}
