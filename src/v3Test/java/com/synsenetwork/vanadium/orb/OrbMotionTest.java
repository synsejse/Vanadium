package com.synsenetwork.vanadium.orb;

import com.synsenetwork.vanadium.drop.DropEvidence;
import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.drop.DropTerrain;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class OrbMotionTest {
    private static final double GRAVITY = 0.03;
    private static final float AIR_DRAG = 0.98F;
    private static final double TOLERANCE = 1.0E-9;
    private static final int AGE = 5;
    private static final BlockPos FLOOR = BlockPos.ZERO;
    private static final Vec3 LYING = DropTerrain.LYING;
    private static final UUID PLAYER = new UUID(2, 1);

    /** More than any orb here needs to come to rest. */
    private static final int MANY_TURNS = 400;

    private final OrbMotion motion = new OrbMotion();
    private final DropTerrain stone = DropTerrain.stone();

    @Test
    void anOrbFallsAndBouncesAsInVanilla() {
        OrbState orb = OrbScene.orb(LYING.add(0.0, 2.0, 0.0), Vec3.ZERO, false, AGE);
        double y = orb.pose().position().y;
        double speed = 0.0;
        int turns = 0;
        while (y + speed - GRAVITY > LYING.y) {
            speed -= GRAVITY;
            y += speed;
            speed *= AIR_DRAG;
            turns++;

            orb = this.next(orb, this.stone);
            assertEquals(y, orb.pose().position().y, TOLERANCE);
            assertEquals(speed, orb.pose().velocity().y, TOLERANCE);
            assertFalse(orb.pose().onGround());
        }
        assertTrue(turns > 1);

        orb = this.next(orb, this.stone);
        assertEquals(LYING.y, orb.pose().position().y, TOLERANCE);
        assertEquals((GRAVITY - speed) * 0.4, orb.pose().velocity().y, TOLERANCE);
        assertTrue(orb.pose().onGround());
        assertFalse(orb.resting());
        assertEquals(1, orb.landings());
        assertEquals(2.0, orb.landedFrom(), 1.0E-5);
        assertEquals(Optional.of(FLOOR), evidenceOf(orb).support());
        assertEquals(AGE + turns + 1, orb.age());

        orb = this.next(orb, this.stone);
        assertTrue(orb.pose().position().y > LYING.y, "the orb does not bounce");
    }

    @Test
    void anOrbComesToRestAndStaysThereUntilItsBlockGoes() {
        OrbState orb = this.untilResting(OrbScene.orb(LYING.add(0.0, 2.0, 0.0), Vec3.ZERO, false, AGE));
        assertEquals(LYING.y, orb.pose().position().y, TOLERANCE);
        assertTrue(orb.pose().onGround());
        assertEquals(Vec3.ZERO, orb.pose().velocity());

        OrbState later = this.next(orb, this.stone);
        assertSame(orb.pose(), later.pose());
        assertSame(orb.evidence(), later.evidence());
        assertEquals(orb.age() + 1, later.age());
        assertEquals(orb.landings(), later.landings());

        this.stone.place(FLOOR, Blocks.AIR.defaultBlockState());
        later = this.next(this.next(later, this.stone), this.stone);
        assertFalse(later.pose().onGround());
        assertTrue(later.pose().position().y < LYING.y, "the orb hangs in the air");
    }

    /** From rest, which a player ends. */
    @Test
    void aPlayerAttractsAnOrb() {
        OrbState orb = this.untilResting(OrbScene.orb(LYING, Vec3.ZERO, true, AGE));
        Vec3 position = LYING.add(4.0, 0.0, 0.0);
        OrbTarget player = OrbTargetsTest.player(PLAYER, position, true);
        OrbState next = this.next(orb, this.stone, new OrbTargets(List.of(player)));

        Vec3 way = player.aim().subtract(LYING);
        double power = 1.0 - way.length() / 8.0;
        double pulled = power * power * 0.1 * way.x / way.length();
        assertEquals(PLAYER, next.followed());
        assertFalse(next.resting());
        assertEquals(LYING.x + pulled, next.pose().position().x, TOLERANCE);

        double distance = position.distanceTo(next.pose().position());
        for (int i = 0; i < 20; i++) {
            next = this.next(next, this.stone, new OrbTargets(List.of(player)));
            assertTrue(position.distanceTo(next.pose().position()) < distance, "the orb does not come nearer");
            distance = position.distanceTo(next.pose().position());
        }

        next = this.next(next, this.stone);
        assertNull(next.followed(), "the orb follows a player who has left");
        assertTrue(this.untilResting(next).resting());
    }

    @Test
    void anOrbSlidesAsFarAsItsBlockLetsIt() {
        Vec3 velocity = new Vec3(0.2, 0.0, 0.0);
        OrbState onStone = this.next(OrbScene.orb(LYING, velocity, true, AGE), this.stone);
        OrbState onIce = this.next(OrbScene.orb(LYING, velocity, true, AGE), DropTerrain.floorOf(Blocks.ICE));

        assertEquals(LYING.x + velocity.x, onStone.pose().position().x, TOLERANCE);
        assertEquals(velocity.x * (AIR_DRAG * Blocks.STONE.getFriction()), onStone.pose().velocity().x, TOLERANCE);
        assertEquals(velocity.x * (AIR_DRAG * Blocks.ICE.getFriction()), onIce.pose().velocity().x, TOLERANCE);
        assertTrue(this.untilResting(onStone).pose().position().x > onStone.pose().position().x);
    }

    @Test
    void aWallStopsAnOrb() {
        this.stone.place(new BlockPos(1, 1, 0), Blocks.STONE.defaultBlockState());
        OrbState orb = this.next(OrbScene.orb(LYING, new Vec3(0.6, 0.0, 0.1), true, AGE), this.stone);

        assertEquals(1.0 - OrbScene.SIZE.width() / 2.0, orb.pose().position().x, 1.0E-6);
        assertEquals(LYING.z + 0.1, orb.pose().position().z, TOLERANCE);
        assertEquals(0.0, orb.pose().velocity().x);
        assertTrue(orb.pose().blocked());
    }

    @Test
    void blocksThatDoSomethingAreLeftToVanilla() {
        for (BlockState inside : List.of(Blocks.WATER.defaultBlockState(), Blocks.LAVA.defaultBlockState(),
                Blocks.COBWEB.defaultBlockState(), Blocks.NETHER_PORTAL.defaultBlockState(),
                Blocks.STONE.defaultBlockState())) {
            DropTerrain terrain = DropTerrain.stone();
            terrain.place(FLOOR.above(), inside);
            this.checkHandedBack(OrbScene.orb(LYING, Vec3.ZERO, true, AGE), terrain, inside);
        }
        for (BlockState below : List.of(Blocks.SOUL_SAND.defaultBlockState(), Blocks.SLIME_BLOCK.defaultBlockState(),
                Blocks.MAGMA_BLOCK.defaultBlockState())) {
            this.checkHandedBack(OrbScene.orb(LYING, Vec3.ZERO, true, AGE), DropTerrain.floorOf(below.getBlock()),
                    below);
        }
    }

    /** What a turn knew about the blocks is out of date then, also for an orb that lies still. */
    @Test
    void waterThatComesToAnOrbAtRestIsLeftToVanilla() {
        OrbState orb = this.untilResting(OrbScene.orb(LYING, Vec3.ZERO, true, AGE));
        this.stone.place(FLOOR.above(), Blocks.WATER.defaultBlockState());
        this.checkHandedBack(orb, this.stone, Blocks.WATER.defaultBlockState());
    }

    /** With its age: motion and age belong to the same turn. */
    @Test
    void anOrbWaitsForTerrainAndAtTheEndOfItsRange() {
        OrbState orb = OrbScene.orb(LYING, new Vec3(0.5, 0.0, 0.0), true, AGE);
        DropRange narrow = new DropRange(OrbScene.SIZE.box(LYING).inflate(0.25));
        assertNull(this.motion.advance(orb, narrow, DropTerrain.BLOCKS, this.stone, OrbTargets.NONE, 1));
        assertNotNull(this.advance(orb, this.stone, OrbTargets.NONE));

        this.stone.takeAway(SectionPos.of(FLOOR));
        assertNull(this.advance(orb, this.stone, OrbTargets.NONE));
    }

    @Test
    void anOrbWhoseTimeIsOverGetsNoOtherTurn() {
        OrbState orb = this.next(OrbScene.orb(LYING, Vec3.ZERO, true, OrbState.LIFETIME - 2), this.stone);
        assertFalse(orb.isOver());
        orb = this.next(orb, this.stone);
        assertTrue(orb.isOver());
        assertFalse(orb.handedBack());
    }

    private void checkHandedBack(OrbState orb, DropTerrain terrain, BlockState state) {
        OrbState next = this.next(orb, terrain);
        assertTrue(next.handedBack(), () -> state + " is not left to vanilla");
        assertEquals(orb.pose(), next.pose(), () -> state + " has moved the orb");
        assertEquals(orb.age(), next.age());
    }

    private OrbState untilResting(OrbState orb) {
        OrbState current = orb;
        for (int i = 0; i < MANY_TURNS && !current.resting(); i++) {
            current = this.next(current, this.stone);
        }
        assertTrue(current.resting(), "the orb does not come to rest");
        return current;
    }

    private static DropEvidence evidenceOf(OrbState orb) {
        return Objects.requireNonNull(orb.evidence(), "the turn has found out nothing");
    }

    private OrbState next(OrbState orb, DropTerrain terrain) {
        return this.next(orb, terrain, OrbTargets.NONE);
    }

    private OrbState next(OrbState orb, DropTerrain terrain, OrbTargets targets) {
        return Objects.requireNonNull(this.advance(orb, terrain, targets), "the orb has to wait");
    }

    private @Nullable OrbState advance(OrbState orb, DropTerrain terrain, OrbTargets targets) {
        return this.motion.advance(orb, OrbScene.rangeAround(orb.pose().position()), DropTerrain.BLOCKS, terrain,
                targets, orb.lastTurn() + 1);
    }
}
