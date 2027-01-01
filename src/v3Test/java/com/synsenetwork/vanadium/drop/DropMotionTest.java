package com.synsenetwork.vanadium.drop;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DropMotionTest {
    private static final double GRAVITY = 0.04;
    private static final float AIR_DRAG = 0.98F;
    private static final double TOLERANCE = 1.0E-9;
    private static final DropTimers TIMERS = new DropTimers(5, 10);
    private static final BlockPos FLOOR = BlockPos.ZERO;

    private final DropMotion motion = new DropMotion();
    private final DropTerrain stone = DropTerrain.stone();

    @Test
    void anItemFallsAsInVanillaAndLandsOnce() {
        Vec3 start = new Vec3(0.5, 3.0, 0.5);
        DropState drop = DropTerrain.drop(start, Vec3.ZERO, false, TIMERS);
        double y = start.y;
        double speed = 0.0;
        int turns = 0;
        while (y + speed - GRAVITY > 1.0) {
            speed -= GRAVITY;
            y += speed;
            speed *= AIR_DRAG;
            turns++;

            drop = this.next(drop, this.stone);
            assertEquals(y, drop.pose().position().y, TOLERANCE);
            assertEquals(speed, drop.pose().velocity().y, TOLERANCE);
            assertEquals(start.y - y, drop.pose().fallDistance(), 1.0E-5);
            assertFalse(drop.pose().onGround());
            assertEquals(Optional.empty(), evidenceOf(drop).support());
        }
        assertTrue(turns > 1);

        drop = this.next(drop, this.stone);
        assertEquals(DropTerrain.LYING.y, drop.pose().position().y, TOLERANCE);
        assertEquals(Vec3.ZERO, drop.pose().velocity());
        assertTrue(drop.pose().onGround());
        assertEquals(0.0, drop.pose().fallDistance());
        assertEquals(1, drop.landings());
        assertEquals(2.0, drop.landedFrom(), 1.0E-5);
        assertEquals(Optional.of(FLOOR), evidenceOf(drop).support());
        assertEquals(new DropTimers(TIMERS.age() + turns + 1, TIMERS.pickupDelay() - Math.min(turns + 1, 10)),
                drop.timers());

        for (int i = 0; i < 8; i++) {
            drop = this.next(drop, this.stone);
        }
        assertEquals(1, drop.landings());
    }

    /** Gravity adds up in between, as in vanilla. */
    @Test
    void anItemAtRestMovesInEveryFourthTick() {
        DropState drop = lying(TIMERS);
        for (int tick = 1; tick <= 8; tick++) {
            drop = this.next(drop, this.stone);
            assertEquals(-GRAVITY * (tick % 4), drop.pose().velocity().y, TOLERANCE);
            assertEquals(DropTerrain.LYING, drop.pose().position());
            assertTrue(drop.pose().onGround());
            assertEquals(TIMERS.age() + tick, drop.timers().age());
            assertEquals(TIMERS.pickupDelay() - tick, drop.timers().pickupDelay());
        }
    }

    @Test
    void anItemSlidesAsFarAsItsBlockLetsIt() {
        Vec3 velocity = new Vec3(0.2, 0.0, 0.0);
        DropState onStone = this.next(DropTerrain.drop(DropTerrain.LYING, velocity, true, TIMERS), this.stone);
        DropState onIce = this.next(DropTerrain.drop(DropTerrain.LYING, velocity, true, TIMERS),
                DropTerrain.floorOf(Blocks.ICE));

        assertEquals(DropTerrain.LYING.x + velocity.x, onStone.pose().position().x, TOLERANCE);
        assertEquals(velocity.x * (AIR_DRAG * Blocks.STONE.getFriction()), onStone.pose().velocity().x, TOLERANCE);
        assertEquals(velocity.x * (AIR_DRAG * Blocks.ICE.getFriction()), onIce.pose().velocity().x, TOLERANCE);
    }

    @Test
    void aWallStopsAnItem() {
        this.stone.place(new BlockPos(1, 1, 0), Blocks.STONE.defaultBlockState());
        DropState drop = this.next(DropTerrain.drop(DropTerrain.LYING, new Vec3(0.6, 0.0, 0.1), true, TIMERS),
                this.stone);

        assertEquals(1.0 - DropTerrain.SIZE.width() / 2.0, drop.pose().position().x, 1.0E-6);
        assertEquals(DropTerrain.LYING.z + 0.1, drop.pose().position().z, TOLERANCE);
        assertEquals(0.0, drop.pose().velocity().x);
        assertTrue(drop.pose().velocity().z > 0.0);
        assertTrue(drop.pose().blocked());
    }

    @Test
    void theNearestOfSeveralBlocksHoldsAnItem() {
        DropState left = this.next(DropTerrain.drop(new Vec3(0.95, 1.0, 0.5), Vec3.ZERO, true, TIMERS), this.stone);
        DropState right = this.next(DropTerrain.drop(new Vec3(1.05, 1.0, 0.5), Vec3.ZERO, true, TIMERS), this.stone);

        assertEquals(Optional.of(FLOOR), evidenceOf(left).support());
        assertEquals(Optional.of(FLOOR.east()), evidenceOf(right).support());
    }

    @Test
    void blocksThatDoSomethingAreLeftToVanilla() {
        for (BlockState inside : List.of(Blocks.WATER.defaultBlockState(), Blocks.LAVA.defaultBlockState(),
                Blocks.COBWEB.defaultBlockState(), Blocks.STONE_PRESSURE_PLATE.defaultBlockState(),
                Blocks.FIRE.defaultBlockState(), Blocks.NETHER_PORTAL.defaultBlockState())) {
            DropTerrain terrain = DropTerrain.stone();
            terrain.place(FLOOR.above(), inside);
            this.checkHandedBack(lying(TIMERS), terrain, inside);
        }
        for (BlockState below : List.of(Blocks.SOUL_SAND.defaultBlockState(), Blocks.SLIME_BLOCK.defaultBlockState(),
                Blocks.MAGMA_BLOCK.defaultBlockState(), Blocks.HOPPER.defaultBlockState())) {
            this.checkHandedBack(lying(TIMERS), DropTerrain.floorOf(below.getBlock()), below);
        }
    }

    /** Its box begins below the block that the item is in. */
    @Test
    void anItemOnAFenceIsLeftToVanilla() {
        DropState drop = DropTerrain.drop(new Vec3(0.5, 1.5, 0.5), Vec3.ZERO, true, TIMERS);
        this.checkHandedBack(drop, DropTerrain.floorOf(Blocks.OAK_FENCE), Blocks.OAK_FENCE.defaultBlockState());
    }

    /** Vanilla slides an item on the wall itself then, and not on what is under it. */
    @Test
    void anItemOnALowBlockWithTheTagOfWallsIsLeftToVanilla() {
        DropTerrain slabs = DropTerrain.floorOf(Blocks.SMOOTH_STONE_SLAB);
        DropState drop = DropTerrain.drop(new Vec3(0.5, 0.5, 0.5), Vec3.ZERO, true, TIMERS);
        assertFalse(this.next(drop, slabs).handedBack());

        try (TaggedBlock _ = new TaggedBlock(Blocks.SMOOTH_STONE_SLAB, BlockTags.WALLS)) {
            DropState next = this.motion.advance(drop, DropTerrain.rangeAround(drop.pose().position()),
                    DropBlocks.ofRegisteredBlocks(), slabs, 1);
            assertTrue(Objects.requireNonNull(next, "the item has to wait").handedBack());
        }
    }

    @Test
    void anItemInABlockIsLeftToVanilla() {
        this.stone.place(FLOOR.above(), Blocks.STONE.defaultBlockState());
        this.checkHandedBack(lying(TIMERS), this.stone, Blocks.STONE.defaultBlockState());
    }

    @Test
    void anItemThatIsTooFastIsLeftToVanilla() {
        DropState drop = DropTerrain.drop(DropTerrain.LYING.add(0.0, 2.0, 0.0),
                new Vec3(DropMotion.MAX_SPEED + 0.1, 0.0, 0.0), false, TIMERS);
        DropState next = this.next(drop, this.stone);
        assertTrue(next.handedBack());
        assertEquals(drop.pose(), next.pose());
    }

    @Test
    void anItemWaitsForTerrain() {
        this.stone.takeAway(SectionPos.of(FLOOR));
        assertNull(this.advance(lying(TIMERS), this.stone));
    }

    /** With its timers: motion and age belong to the same turn. */
    @Test
    void anItemWaitsAtTheEndOfItsRange() {
        DropState drop = DropTerrain.drop(DropTerrain.LYING, new Vec3(0.5, 0.0, 0.0), true, TIMERS);
        DropRange narrow = new DropRange(DropTerrain.SIZE.box(DropTerrain.LYING).inflate(0.25));
        assertNull(this.motion.advance(drop, narrow, DropTerrain.BLOCKS, this.stone, 1));
        assertNotNull(this.advance(drop, this.stone));
    }

    @Test
    void evidenceLastsAsLongAsTheTerrain() {
        DropState first = this.next(lying(TIMERS), this.stone);
        DropState second = this.next(first, this.stone);
        assertSame(evidenceOf(first), second.evidence());
        assertTrue(evidenceOf(second).isCurrent(this.stone));

        this.stone.place(FLOOR.offset(3, 0, 3), Blocks.DIRT.defaultBlockState());
        assertFalse(evidenceOf(second).isCurrent(this.stone));
        DropState third = this.next(second, this.stone);
        assertTrue(evidenceOf(third).isCurrent(this.stone));
    }

    @Test
    void anItemFallsWhenItsBlockGoes() {
        DropState drop = this.next(lying(TIMERS), this.stone);
        this.stone.place(FLOOR, Blocks.AIR.defaultBlockState());

        drop = this.next(drop, this.stone);
        assertNull(drop.evidence(), "the server thread is told that the item still lies on something");
        for (int i = 0; i < 3; i++) {
            drop = this.next(drop, this.stone);
        }
        assertFalse(drop.pose().onGround());
        assertTrue(drop.pose().position().y < DropTerrain.LYING.y);
    }

    @Test
    void anItemWhoseTimeIsOverGetsNoOtherTurn() {
        DropState drop = this.next(lying(new DropTimers(DropTimers.LIFETIME - 2, 0)), this.stone);
        assertFalse(drop.isOver());
        drop = this.next(drop, this.stone);
        assertTrue(drop.isOver());
        assertFalse(drop.handedBack());
    }

    private void checkHandedBack(DropState drop, DropTerrain terrain, BlockState state) {
        DropState next = this.next(drop, terrain);
        assertTrue(next.handedBack(), () -> state + " is not left to vanilla");
        assertEquals(drop.pose(), next.pose(), () -> state + " has moved the item");
        assertEquals(drop.timers(), next.timers());
        assertEquals(drop.ticks(), next.ticks());
    }

    private static DropState lying(DropTimers timers) {
        return DropTerrain.drop(DropTerrain.LYING, Vec3.ZERO, true, timers);
    }

    private static DropEvidence evidenceOf(DropState drop) {
        return Objects.requireNonNull(drop.evidence(), "the turn has found out nothing");
    }

    private DropState next(DropState drop, DropTerrain terrain) {
        return Objects.requireNonNull(this.advance(drop, terrain), "the item has to wait");
    }

    private @Nullable DropState advance(DropState drop, DropTerrain terrain) {
        return this.motion.advance(drop, DropTerrain.rangeAround(drop.pose().position()),
                DropTerrain.BLOCKS, terrain, drop.lastTurn() + 1);
    }
}
