package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.drop.DropTerrain;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FallMotionTest {
    private static final double GRAVITY = 0.04;
    private static final float AIR_DRAG = 0.98F;
    private static final double TOLERANCE = 1.0E-9;
    private static final int TIME = 5;
    private static final BlockPos ABOVE_FLOOR = BlockPos.containing(FallScene.LANDED);
    private static final Vec3 IN_THE_AIR = FallScene.LANDED.add(0.0, 3.0, 0.0);

    private final FallMotion motion = new FallMotion(FallScene.MIN_Y, FallScene.MAX_Y);
    private final DropTerrain terrain = DropTerrain.stone();

    /** The tick in which it would land is vanilla's as a whole, so the block stays where it was before. */
    @Test
    void aBlockFallsAsInVanillaUntilTheTickInWhichItLands() {
        FallState fall = FallScene.fall(IN_THE_AIR, Vec3.ZERO, TIME);
        double y = IN_THE_AIR.y;
        double speed = 0.0;
        int turns = 0;
        while (y + speed - GRAVITY > FallScene.LANDED.y) {
            speed -= GRAVITY;
            y += speed;
            speed *= AIR_DRAG;
            turns++;

            fall = this.next(fall);
            assertFalse(fall.handedBack());
            assertEquals(y, fall.pose().position().y, TOLERANCE);
            assertEquals(speed, fall.pose().velocity().y, TOLERANCE);
            assertEquals(IN_THE_AIR.y - y, fall.pose().fallDistance(), 1.0E-5);
            assertEquals(TIME + turns, fall.time());
            assertFalse(fall.pose().onGround());
        }
        assertTrue(turns > 1);

        assertEquals(fall.handBack(), this.next(fall));
    }

    @Test
    void aPushedBlockAlsoMovesSideways() {
        FallState fall = this.next(FallScene.fall(IN_THE_AIR, new Vec3(0.3, 0.5, -0.1), TIME));

        assertEquals(0.0, fall.pose().position().distanceTo(IN_THE_AIR.add(0.3, 0.46, -0.1)), TOLERANCE);
        assertEquals(0.3 * AIR_DRAG, fall.pose().velocity().x, TOLERANCE);
        assertEquals(0.0, fall.pose().fallDistance(), "it has fallen on its way up");
    }

    @Test
    void aWallBesideThePathStopsAPushedBlock() {
        this.terrain.place(BlockPos.containing(IN_THE_AIR).east(), Blocks.STONE.defaultBlockState());

        assertFalse(this.next(FallScene.fall(IN_THE_AIR, Vec3.ZERO, TIME)).handedBack());
        assertTrue(this.next(FallScene.fall(IN_THE_AIR, new Vec3(0.3, 0.0, 0.0), TIME)).handedBack());
    }

    @Test
    void blocksThatDoNothingDoNotStopIt() {
        for (Block block : new Block[] {Blocks.SHORT_GRASS, Blocks.TORCH}) {
            this.terrain.place(ABOVE_FLOOR, block.defaultBlockState());
            assertFalse(this.next(aboveFloor()).handedBack(), block::toString);
        }
    }

    /** Also those without a shape, and what changes only the speed of what is above it. */
    @Test
    void vanillaGoesOnWhereABlockDoesSomething() {
        for (Block block : new Block[] {Blocks.WATER, Blocks.LAVA, Blocks.COBWEB, Blocks.FIRE, Blocks.NETHER_PORTAL,
                Blocks.POWDER_SNOW, Blocks.MOVING_PISTON, Blocks.STONE}) {
            this.terrain.place(ABOVE_FLOOR, block.defaultBlockState());
            FallState fall = aboveFloor();
            assertEquals(fall.handBack(), this.next(fall), block::toString);
        }

        this.terrain.place(ABOVE_FLOOR, Blocks.AIR.defaultBlockState());
        assertFalse(this.next(aboveFloor()).handedBack());
        this.terrain.place(ABOVE_FLOOR.below(), Blocks.SOUL_SAND.defaultBlockState());
        assertTrue(this.next(aboveFloor()).handedBack());
    }

    @Test
    void aBlockWaitsForMissingTerrain() {
        this.terrain.takeAway(SectionPos.of(ABOVE_FLOOR));
        assertNull(this.advance(FallScene.fall(IN_THE_AIR, Vec3.ZERO, TIME), FallScene.rangeAround(IN_THE_AIR)));
    }

    @Test
    void aBlockWaitsAtTheEdgeOfItsRange() {
        FallState fall = FallScene.fall(IN_THE_AIR, Vec3.ZERO, TIME);
        assertNull(this.advance(fall, new DropRange(FallScene.SIZE.box(IN_THE_AIR))));
        assertNotNull(this.advance(fall, new DropRange(FallScene.SIZE.box(IN_THE_AIR).inflate(1.0))));
    }

    @Test
    void vanillaEndsAFallThatTakesTooLong() {
        FallState last = this.next(FallScene.fall(IN_THE_AIR, Vec3.ZERO, FallMotion.LIFETIME - 1));
        assertFalse(last.handedBack());
        assertEquals(FallMotion.LIFETIME, last.time());
        assertTrue(this.next(last).handedBack());
    }

    @Test
    void vanillaHasWhatLeavesTheWorldOrIsTooFast() {
        assertTrue(this.next(FallScene.fall(new Vec3(0.5, FallScene.MIN_Y + 1, 0.5), Vec3.ZERO, TIME)).handedBack());
        assertTrue(this.next(FallScene.fall(new Vec3(0.5, FallScene.MAX_Y + 2, 0.5), Vec3.ZERO, TIME)).handedBack());
        assertTrue(this.next(FallScene.fall(IN_THE_AIR, new Vec3(4.0, 0.0, 0.0), TIME)).handedBack());
        assertTrue(this.next(FallScene.fall(IN_THE_AIR, new Vec3(Double.NaN, 0.0, 0.0), TIME)).handedBack());
    }

    /** In the first tick it comes into the block on the floor. */
    private static FallState aboveFloor() {
        return FallScene.fall(FallScene.LANDED.add(0.0, 1.0, 0.0), new Vec3(0.0, -0.1, 0.0), TIME);
    }

    private FallState next(FallState fall) {
        return Objects.requireNonNull(this.advance(fall, FallScene.rangeAround(fall.pose().position())),
                "the block has to wait");
    }

    private @Nullable FallState advance(FallState fall, DropRange range) {
        return this.motion.advance(fall, range, FallScene.BLOCKS, this.terrain, fall.lastTurn() + 1);
    }
}
