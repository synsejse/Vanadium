package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MobMotionTest {
    private static final double ROUNDING = 1.0E-6;
    /** What gravity leaves of a standing body's velocity, in vanilla too. */
    private static final double STANDING_Y = -0.08 * 0.98F;

    private final FlatTerrain terrain = new FlatTerrain();
    private final MobMotion motion = new MobMotion(FlatTerrain.GROUND);

    @Test
    void gravityPullsAsInVanilla() {
        MobBody body = this.advance(FlatTerrain.body(new Vec3(0.5, 5.0, 0.5), Vec3.ZERO, false), Vec3.ZERO);
        assertEquals(5.0, body.pose().position().y, ROUNDING);
        assertEquals(STANDING_Y, body.pose().velocity().y, ROUNDING);

        body = this.advance(body, Vec3.ZERO);
        assertEquals(5.0 + STANDING_Y, body.pose().position().y, ROUNDING);
        assertEquals((STANDING_Y - 0.08) * 0.98F, body.pose().velocity().y, ROUNDING);
        assertEquals(-STANDING_Y, body.pose().fallDistance(), ROUNDING);
        assertFalse(body.pose().onGround());
    }

    @Test
    void aShortFallLandsOnce() {
        MobBody body = FlatTerrain.body(new Vec3(-0.5, 1.0, -0.5), Vec3.ZERO, false);
        for (int turn = 0; turn < 20; turn++) {
            body = this.advance(body, Vec3.ZERO);
        }

        assertEquals(0.0, body.pose().position().y, ROUNDING);
        assertTrue(body.pose().onGround());
        assertEquals(0.0, body.pose().fallDistance());
        assertEquals(1, body.landings());
        assertEquals(1.0, body.landedFrom(), ROUNDING);
    }

    /** A landing that can hurt is vanilla's, and so is the fall from where it gets too deep. */
    @Test
    void aDeepFallIsHandedBackInTheAir() {
        MobBody body = FlatTerrain.body(new Vec3(0.5, 10.0, 0.5), Vec3.ZERO, false);
        for (int turn = 0; turn < 30 && !body.handedBack(); turn++) {
            body = this.advance(body, Vec3.ZERO);
        }

        assertTrue(body.handedBack());
        assertTrue(body.pose().position().y > 8.0);
        assertTrue(body.pose().fallDistance() > 0.0);
    }

    @Test
    void aPushIsUsedOnce() {
        Vec3 impulse = new Vec3(0.2, 0.0, 0.0);
        MobBody body = this.advance(standing(0.5), impulse);
        assertEquals(0.7, body.pose().position().x, ROUNDING);
        assertEquals(impulse, body.impulse());
        // Ground and air slow it down.
        assertEquals(0.2 * 0.6F * 0.91F, body.pose().velocity().x, ROUNDING);

        body = this.advance(body, impulse);
        assertEquals(0.7 + 0.2 * 0.6F * 0.91F, body.pose().position().x, ROUNDING);
    }

    @Test
    void aWallStopsTheBody() {
        this.terrain.put(1, 0, 0, FlatTerrain.STONE);

        MobBody body = this.advance(standing(0.5), new Vec3(0.3, 0.0, 0.0));
        assertEquals(1.0 - 0.45F, body.pose().position().x, ROUNDING);
        assertEquals(0.0, body.pose().velocity().x);
        assertTrue(body.pose().blocked());
    }

    /** As a creeper, whose goals have a speed of their own. Ordinary ground gives the square of the speed per turn. */
    @Test
    void aBodyHuntsFasterThanItStrolls() {
        float speed = 0.25F;
        float strollSpeed = 0.2F;
        MobTraits traits = new MobTraits(0.6F, 1.7F, 1.445F, speed, strollSpeed, 0.08, 0.6F, 0.42F, 1.0F, 1.0F, 1.0,
                null);
        MobBody standing = standing(0.5).withTraits(traits);
        MobBody strolling = new MobBody(traits, standing.pose(),
                standing.intent().walkTo(8.5, 0.5, MobNavigation.MAX_WALK_TURNS), Vec3.ZERO, 0, 0.0, 0, false);
        strolling = this.advance(strolling, Vec3.ZERO);
        assertEquals(0.5 + strollSpeed * strollSpeed, strolling.pose().position().x, ROUNDING);

        Prey prey = new Prey(1, new Vec3(8.5, 0.0, 0.5), 0.6F, 1.8F, 1.62F);
        MobBody hunting = this.motion.advance(standing, new HostInput(Vec3.ZERO, true, null, 0.0, 0.0, prey),
                this.terrain, 1, Vec3.ZERO);
        assertNotNull(hunting);
        assertEquals(0.5 + speed * speed, hunting.pose().position().x, ROUNDING);
    }

    @Test
    void aStrollerJumpsOntoABlock() {
        for (int z = -3; z <= 3; z++) {
            for (int x = 2; x <= 7; x++) {
                this.terrain.put(x, 0, z, FlatTerrain.STONE);
            }
        }
        MobBody body = walking(0.5, 5.5);
        for (int turn = 0; turn < 200 && body.intent().isWalking(); turn++) {
            body = this.advance(body, Vec3.ZERO);
            assertFalse(body.handedBack());
        }

        assertTrue(body.pose().position().x > 4.5, "the body didn't get there");
        assertTrue(body.pose().position().y > 0.9);
    }

    /** It is as wide as the range, so there is no way around it. */
    @Test
    void aStrollerStopsBeforeWater() {
        for (int z = -16; z <= 16; z++) {
            this.terrain.put(3, -1, z, FlatTerrain.WATER);
        }
        MobBody body = walking(0.5, 8.5);
        for (int turn = 0; turn < 100; turn++) {
            body = this.advance(body, Vec3.ZERO);
        }

        assertFalse(body.handedBack());
        assertFalse(body.intent().isWalking());
        assertTrue(body.pose().position().x > 1.0 && body.pose().position().x < 3.0);
    }

    @Test
    void whatIsPushedIntoWaterIsHandedBackBeforeIt() {
        this.terrain.put(1, 0, 0, FlatTerrain.WATER);

        MobBody before = standing(0.5);
        MobBody body = this.advance(before, new Vec3(0.3, 0.0, 0.0));
        assertTrue(body.handedBack());
        assertEquals(before.pose(), body.pose());
        assertEquals(before.impulse(), body.impulse());
    }

    @Test
    void missingTerrainAndTheEndOfTheRangePutTheTurnOff() {
        TerrainView nothing = (_, _, _) -> null;
        assertNull(this.motion.advance(standing(0.5), FlatTerrain.idle(Vec3.ZERO), nothing, 1, Vec3.ZERO));

        MobBody atTheEnd = standing(HostInput.RANGE - 0.1);
        HostInput pushed = FlatTerrain.idle(new Vec3(0.3, 0.0, 0.0));
        assertNull(this.motion.advance(atTheEnd, pushed, this.terrain, 1, Vec3.ZERO));
    }

    /** Also over a worker that other bodies have used in between. */
    @Test
    void theSameInputGivesTheSameStroll() {
        HostInput input = new HostInput(Vec3.ZERO, false, null, 0.0, 0.0);
        MobMotion other = new MobMotion(FlatTerrain.GROUND);
        MobBody first = standing(0.5);
        MobBody second = first;
        boolean strolled = false;
        for (int slot = 1; slot <= 2000; slot++) {
            first = this.motion.advance(first, input, this.terrain, slot, Vec3.ZERO);
            second = other.advance(second, input, this.terrain, slot, Vec3.ZERO);
            assertNotNull(second);
            other.advance(standing(3.5), input, this.terrain, slot, Vec3.ZERO);
            assertEquals(first, second);
            strolled |= first.intent().isWalking();
        }

        assertTrue(strolled, "it never strolled");
        assertEquals(2000, first.lastTurn());
    }

    private MobBody advance(MobBody body, Vec3 impulse) {
        MobBody next = this.motion.advance(body, FlatTerrain.idle(impulse), this.terrain, body.lastTurn() + 1,
                Vec3.ZERO);
        assertNotNull(next);
        return next;
    }

    private static MobBody standing(double x) {
        return FlatTerrain.body(new Vec3(x, 0.0, 0.5), new Vec3(0.0, STANDING_Y, 0.0), true);
    }

    private static MobBody walking(double x, double targetX) {
        MobBody body = standing(x);
        MobIntent intent = MobIntent.none(1).walkTo(targetX, 0.5, 200);
        return new MobBody(body.traits(), body.pose(), intent, body.impulse(), 0, 0.0, 0, false);
    }
}
