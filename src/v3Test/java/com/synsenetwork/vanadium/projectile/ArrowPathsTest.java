package com.synsenetwork.vanadium.projectile;

import com.synsenetwork.vanadium.terrain.ShapeDependence;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ArrowPathsTest {
    private static final int RADIUS = 6;
    private static final int PATHS = 20_000;

    private final FlightTerrain terrain = new FlightTerrain();

    @Test
    void pathsEndWhereVanillasDo() {
        // With holes, parts, several boxes, more height than a block, a fluid and nothing at all. Here and not in a
        // constant: blocks can only be asked for once the terrain has started the registries.
        List<Block> blocks = List.of(Blocks.AIR, Blocks.AIR, Blocks.AIR, Blocks.STONE, Blocks.OAK_FENCE,
                Blocks.STONE_SLAB, Blocks.OAK_STAIRS, Blocks.CHEST, Blocks.WATER, Blocks.LAVA, Blocks.SHORT_GRASS,
                Blocks.LADDER);
        Random random = new Random(1);
        // Around the corner of eight sections, with negative coordinates on one side.
        for (BlockPos pos : BlockPos.betweenClosed(-RADIUS, -RADIUS, -RADIUS, RADIUS, RADIUS, RADIUS)) {
            this.terrain.place(pos.immutable(), blocks.get(random.nextInt(blocks.size())).defaultBlockState());
        }

        int hits = 0;
        int inside = 0;
        for (int i = 0; i < PATHS; i++) {
            Vec3 from = new Vec3(coordinate(random), coordinate(random), coordinate(random));
            Vec3 to = from.add(movement(random), movement(random), movement(random));
            BlockHitResult hit = this.assertAsVanilla(from, to);
            hits += hit.getType() == HitResult.Type.BLOCK ? 1 : 0;
            inside += hit.isInside() ? 1 : 0;
        }
        assertTrue(hits > inside && inside > 0 && hits < PATHS, "the paths don't meet all cases");
    }

    /** On borders and corners of blocks as often as not, where the order of the steps matters. */
    private static double coordinate(Random random) {
        double coordinate = (random.nextDouble() - 0.5) * 2 * RADIUS;
        return random.nextBoolean() ? Math.rint(coordinate * 2) / 2 : coordinate;
    }

    private static double movement(Random random) {
        return switch (random.nextInt(4)) {
            case 0 -> 0.0;
            case 1 -> random.nextInt(-3, 4);
            default -> (random.nextDouble() - 0.5) * 6;
        };
    }

    @Test
    void anArrowWithoutMovementMeetsNothing() {
        this.terrain.place(BlockPos.ZERO, Blocks.STONE.defaultBlockState());
        Vec3 inside = new Vec3(0.5, 0.5, 0.5);
        this.assertAsVanilla(inside, inside);
        this.assertAsVanilla(inside, inside.add(1.0E-4, 0, 0));
    }

    @Test
    void onlyThePathUpToTheFirstBlockHasToBeThere() {
        this.terrain.place(new BlockPos(14, 4, 4), Blocks.STONE.defaultBlockState());
        this.terrain.takeAway(SectionPos.of(1, 0, 0));

        assertNotNull(this.trace(new Vec3(12.5, 4.5, 4.5), new Vec3(18.5, 4.5, 4.5)));
        assertNull(this.trace(new Vec3(12.5, 5.5, 4.5), new Vec3(18.5, 5.5, 4.5)));
    }

    @Test
    void vanillaAnswersForBlocksThatDependOnMoreThanTheirState() {
        Vec3 from = new Vec3(0.5, 0.5, 0.5);
        Vec3 to = new Vec3(3.5, 0.5, 0.5);
        BlockPos pos = new BlockPos(2, 0, 0);

        // The shapes of two change, and the side that is hit of the third comes from another shape.
        for (Block block : List.of(Blocks.MOVING_PISTON, Blocks.SHULKER_BOX, Blocks.HOPPER)) {
            this.terrain.place(pos, block.defaultBlockState());
            assertNull(this.trace(from, to), block::toString);
        }
        this.terrain.place(pos, Blocks.STONE.defaultBlockState(), ShapeDependence.ANY_ENTITY);
        assertNull(this.trace(from, to));
        this.terrain.place(pos, Blocks.WATER.defaultBlockState(), ShapeDependence.FLUID_WALKERS);
        assertNotNull(this.trace(from, to));
    }

    private @Nullable BlockHitResult trace(Vec3 from, Vec3 to) {
        return FlightTerrain.PATHS.trace(from, to, this.terrain);
    }

    private BlockHitResult assertAsVanilla(Vec3 from, Vec3 to) {
        BlockHitResult expected = this.terrain.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, CollisionContext.empty()));
        BlockHitResult actual = this.trace(from, to);
        assertNotNull(actual);
        String path = from + " to " + to;
        assertEquals(expected.getType(), actual.getType(), path);
        assertEquals(expected.getLocation(), actual.getLocation(), path);
        assertEquals(expected.getBlockPos(), actual.getBlockPos(), path);
        assertEquals(expected.getDirection(), actual.getDirection(), path);
        assertEquals(expected.isInside(), actual.isInside(), path);
        return actual;
    }
}
