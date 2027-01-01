package com.synsenetwork.vanadium.mob;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compares the answers with vanilla's own searches, which need no level. */
final class DryLandTest {
    private static final int CASES = 200_000;
    private static final long SEED = 20_270_101;

    /** A grown cow's, in blocks. */
    private static final float WIDTH = 0.9F;
    private static final float HEIGHT = 1.4F;
    private static final float EYE_HEIGHT = 1.3F;

    private static final BlockResponses RESPONSES;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        RESPONSES = BlockResponses.ofRegisteredBlocks();
    }

    private final World world = new World();
    private final DryLand land = new DryLand(this.world::stateId, RESPONSES);

    @Test
    void theSupportIsVanillas() {
        List<BlockState> palette = List.of(state(Blocks.AIR), state(Blocks.AIR), state(Blocks.STONE),
                state(Blocks.STONE), state(Blocks.DIRT_PATH), state(Blocks.STONE_SLAB),
                state(Blocks.STONE_SLAB).setValue(SlabBlock.TYPE, SlabType.TOP), state(Blocks.OAK_FENCE),
                state(Blocks.COBBLESTONE_WALL), state(Blocks.OAK_STAIRS), state(Blocks.SHORT_GRASS),
                state(Blocks.SNOW).setValue(SnowLayerBlock.LAYERS, 3), state(Blocks.SHULKER_BOX),
                state(Blocks.MOVING_PISTON), state(Blocks.ANVIL));
        double[] heights = {0.0, 0.0, 0.0625, 0.25, 0.5, 0.9375, 0.875, 1.0E-7, 5.0E-7, 1.0E-6, 1.0 - 1.0E-7};
        double[] edges = {0.0, 1.0E-9, 1.0E-5, 0.45, 0.5, 0.55, 1.0 - 1.0E-5, 1.0 - 1.0E-9};
        Random random = new Random(SEED);
        int answered = 0;
        for (int i = 0; i < CASES; i++) {
            BlockPos block = randomBlock(random);
            this.world.clear();
            for (BlockPos pos : BlockPos.betweenClosed(block.offset(-2, -2, -2), block.offset(2, 2, 2))) {
                this.world.set(pos, palette.get(random.nextInt(palette.size())));
            }
            Vec3 position = new Vec3(block.getX() + offset(random, edges),
                    block.getY() + heights[random.nextInt(heights.length)], block.getZ() + offset(random, edges));

            int supportY = this.land.supportY(position);
            if (supportY != DryLand.UNKNOWN) {
                answered++;
                assertEquals(new BlockPos(block.getX(), supportY, block.getZ()), this.vanillaSupport(position),
                        () -> "at " + position);
            }
        }
        assertTrue(answered > CASES / 20, "only " + answered + " answers");
    }

    /** What is beside the mob may even move: the block below its middle is nearer. */
    @Test
    void ordinaryGroundIsAlwaysKnown() {
        this.world.set(new BlockPos(-1, -1, -1), state(Blocks.GRASS_BLOCK));
        this.world.set(new BlockPos(-1, 0, -1), state(Blocks.SHORT_GRASS));
        this.world.set(new BlockPos(-2, -1, -1), state(Blocks.MOVING_PISTON));
        this.world.set(new BlockPos(0, -1, -1), state(Blocks.STONE));
        assertEquals(-1, this.land.supportY(new Vec3(-0.01, 0.0, -0.99)));

        this.world.set(new BlockPos(-1, 0, -1), state(Blocks.STONE_SLAB));
        assertEquals(0, this.land.supportY(new Vec3(-0.01, 0.5, -0.99)));
    }

    @Test
    void unclearSupportIsLeftToVanilla() {
        BlockPos below = new BlockPos(-1, -1, -1);
        Vec3 position = new Vec3(-0.5, 0.0, -0.5);
        this.world.set(below, state(Blocks.STONE));
        assertEquals(DryLand.UNKNOWN, this.land.supportY(new Vec3(-1.0, 0.0, -0.5)), "between two blocks");

        for (Block block : List.of(Blocks.MOVING_PISTON, Blocks.SHULKER_BOX, Blocks.POWDER_SNOW, Blocks.SCAFFOLDING,
                Blocks.WATER, Blocks.OAK_FENCE)) {
            this.world.set(below.above(), state(block));
            assertEquals(DryLand.UNKNOWN, this.land.supportY(position), () -> "with its feet in " + block);
        }

        // The mob hangs on a neighbour when its own block goes.
        this.world.set(below.above(), state(Blocks.AIR));
        assertEquals(-1, this.land.supportY(position));
        this.world.set(below, state(Blocks.AIR));
        this.world.set(below.east(), state(Blocks.STONE));
        assertEquals(DryLand.UNKNOWN, this.land.supportY(new Vec3(-0.1, 0.0, -0.5)));

        this.world.unload(below);
        assertEquals(DryLand.UNKNOWN, this.land.supportY(position));
    }

    /** In a world of air every block that could do something has been looked at, or vanilla is asked. */
    @Test
    void noBlockOnTheWayIsSkipped() {
        // The last ones put a side of the box, which vanilla shrinks by a float, exactly on the edge of a block.
        double half = WIDTH / 2.0F;
        double[] edges = {0.0, 1.0E-9, 1.0E-5, 0.05, 0.45, 0.55, 0.95, 1.0 - 1.0E-9, half - 1.0E-5F,
                1.0 - half + 1.0E-5F, 0.5 - 1.0E-5F, 0.5 + 1.0E-5F, 1.0 - 1.0E-5F, 1.0E-5F};
        double[] moves = {0.0, 0.0, 1.0E-9, 1.0E-5, 0.1, 0.6, 1.0, -1.0E-9, -1.0E-5, -0.1, -0.6, -1.0};
        Random random = new Random(SEED);
        int answered = 0;
        for (int i = 0; i < CASES; i++) {
            float width = random.nextBoolean() ? WIDTH : 1.0F;
            float height = random.nextBoolean() ? HEIGHT : 1.0F;
            Vec3 block = Vec3.atLowerCornerOf(randomBlock(random));
            Vec3 from = block.add(offset(random, edges), offset(random, edges), offset(random, edges));
            Vec3 to = random.nextBoolean()
                    ? from.add(move(random, moves), move(random, moves), move(random, moves))
                    : block.add(offset(random, edges), offset(random, edges), offset(random, edges));

            this.world.asked.clear();
            if (!this.land.ignoresMovement(from, to, width, height)) {
                continue;
            }
            answered++;
            AABB box = EntityDimensions.scalable(width, height).makeBoundingBox(to).deflate(1.0E-5F);
            BlockGetter.forEachBlockIntersectedBetween(from, to, box, (pos, _) -> {
                assertTrue(this.world.asked.contains(pos), () -> pos + " between " + from + " and " + to);
                return true;
            });
            for (BlockPos pos : fluidsSearched(EntityDimensions.scalable(width, height).makeBoundingBox(to))) {
                assertTrue(this.world.asked.contains(pos), () -> pos + " for fluids at " + to);
            }
        }
        assertTrue(answered > CASES / 2, "only " + answered + " answers");
    }

    @Test
    void aStandingMobLooksAtNoMoreThanItsOwnBlocks() {
        Vec3 position = new Vec3(-0.5, 0.0, -0.5);
        assertTrue(this.land.ignoresMovement(position, position, WIDTH, HEIGHT));
        assertEquals(Set.of(new BlockPos(-1, 0, -1), new BlockPos(-1, 1, -1)), this.world.asked);
    }

    @Test
    void whatActsOnAMobIsLeftToVanilla() {
        Vec3 from = new Vec3(-0.5, 0.0, -0.5);
        Vec3 to = new Vec3(-0.9, 0.0, -0.5);
        // Only its side comes into this one.
        BlockPos entered = new BlockPos(-2, 1, -1);
        List<Block> acting = List.of(Blocks.WATER, Blocks.LAVA, Blocks.BUBBLE_COLUMN, Blocks.FIRE, Blocks.SOUL_FIRE,
                Blocks.CAMPFIRE, Blocks.CACTUS, Blocks.COBWEB, Blocks.POWDER_SNOW, Blocks.SWEET_BERRY_BUSH,
                Blocks.WITHER_ROSE, Blocks.HONEY_BLOCK, Blocks.NETHER_PORTAL, Blocks.END_PORTAL, Blocks.END_GATEWAY,
                Blocks.STONE_PRESSURE_PLATE, Blocks.TRIPWIRE, Blocks.DETECTOR_RAIL, Blocks.LAVA_CAULDRON,
                Blocks.WATER_CAULDRON, Blocks.BIG_DRIPLEAF, Blocks.SEAGRASS);
        for (Block block : acting) {
            this.world.set(entered, state(block));
            assertFalse(this.land.ignoresMovement(from, to, WIDTH, HEIGHT), () -> "into " + block);
            assertTrue(this.land.ignoresMovement(from, from, WIDTH, HEIGHT), () -> "beside " + block);
        }
        this.world.set(entered, state(Blocks.STONE_SLAB).setValue(SlabBlock.WATERLOGGED, true));
        assertFalse(this.land.ignoresMovement(from, to, WIDTH, HEIGHT), "into a waterlogged slab");

        this.world.set(entered, state(Blocks.SHORT_GRASS));
        assertTrue(this.land.ignoresMovement(from, to, WIDTH, HEIGHT));
        assertFalse(this.land.ignoresMovement(from, from.add(20.0, 0.0, 0.0), WIDTH, HEIGHT), "a teleport");

        this.world.unload(entered);
        assertFalse(this.land.ignoresMovement(from, to, WIDTH, HEIGHT), "into a chunk that isn't loaded");
    }

    @Test
    void blocksThatNoticeStepsAreLeftToVanilla() {
        BlockPos below = new BlockPos(-1, -1, -1);
        for (Block block : List.of(Blocks.MAGMA_BLOCK, Blocks.REDSTONE_ORE, Blocks.SLIME_BLOCK, Blocks.TURTLE_EGG,
                Blocks.SCULK_SENSOR, Blocks.SCULK_SHRIEKER)) {
            this.world.set(below, state(block));
            assertFalse(this.land.ignoresStep(-1, -1, -1), () -> "on " + block);
        }
        this.world.set(below, state(Blocks.GRASS_BLOCK));
        assertTrue(this.land.ignoresStep(-1, -1, -1));
        this.world.unload(below);
        assertFalse(this.land.ignoresStep(-1, -1, -1));
    }

    /** Stricter than vanilla, which also asks whether the block suffocates: nothing at all may be at the eyes. */
    @Test
    void freeEyesAreInNoBlock() {
        List<BlockState> palette = List.of(state(Blocks.AIR), state(Blocks.AIR), state(Blocks.AIR),
                state(Blocks.SHORT_GRASS), state(Blocks.STONE), state(Blocks.STONE_SLAB), state(Blocks.OAK_FENCE),
                state(Blocks.STONE_SLAB).setValue(SlabBlock.TYPE, SlabType.TOP), state(Blocks.MOSS_CARPET),
                state(Blocks.SHULKER_BOX), state(Blocks.MOVING_PISTON), state(Blocks.OAK_STAIRS));
        // The last ones put the eyes or a side of their box exactly on the edge of a block, and on a slab and a carpet.
        double eyeHeight = EYE_HEIGHT;
        double half = WIDTH * 0.8F / 2.0;
        double[] edges = {0.0, 1.0E-9, 0.45, 0.5, half, 1.0 - half, 1.0 - 1.0E-9};
        double[] heights = {0.0, 0.0625, 0.5, 2.0 - eyeHeight, 2.0 - eyeHeight + 4.0E-7, 2.0 - eyeHeight - 4.0E-7,
                1.5 - eyeHeight, 1.5 - eyeHeight + 1.0E-6, 1.0625 - eyeHeight + 1.0};
        Random random = new Random(SEED);
        int answered = 0;
        for (int i = 0; i < CASES; i++) {
            BlockPos block = randomBlock(random);
            this.world.clear();
            for (BlockPos pos : BlockPos.betweenClosed(block.offset(-1, 0, -1), block.offset(1, 3, 1))) {
                this.world.set(pos, palette.get(random.nextInt(palette.size())));
            }
            Vec3 position = new Vec3(block.getX() + offset(random, edges),
                    block.getY() + heights[random.nextInt(heights.length)], block.getZ() + offset(random, edges));
            if (!this.land.leavesEyesFree(position, WIDTH, EYE_HEIGHT)) {
                continue;
            }

            answered++;
            // As Entity.isInWall has it.
            float width = WIDTH * 0.8F;
            AABB eyes = AABB.ofSize(new Vec3(position.x, position.y + EYE_HEIGHT, position.z), width, 1.0E-6, width);
            BlockPos.betweenClosedStream(eyes).forEach(pos -> assertFalse(Shapes.joinIsNotEmpty(
                    this.world.getBlockState(pos).getCollisionShape(this.world, pos).move(pos), Shapes.create(eyes),
                    BooleanOp.AND), () -> "in " + this.world.getBlockState(pos) + " at " + position));
        }
        assertTrue(answered > CASES / 20, "only " + answered + " answers");
    }

    @Test
    void aBlockAtTheEyesIsLeftToVanilla() {
        Vec3 position = new Vec3(-0.5, 0.0, -0.5);
        BlockPos eyes = new BlockPos(-1, 1, -1);
        assertTrue(this.land.leavesEyesFree(position, WIDTH, EYE_HEIGHT));
        this.world.set(eyes, state(Blocks.SHORT_GRASS));
        assertTrue(this.land.leavesEyesFree(position, WIDTH, EYE_HEIGHT));
        this.world.set(eyes, state(Blocks.MOSS_CARPET));
        assertTrue(this.land.leavesEyesFree(position, WIDTH, EYE_HEIGHT), "over a carpet");

        for (Block block : List.of(Blocks.STONE, Blocks.SAND, Blocks.GLASS, Blocks.STONE_SLAB, Blocks.SHULKER_BOX,
                Blocks.MOVING_PISTON, Blocks.POWDER_SNOW)) {
            this.world.set(eyes, state(block));
            assertFalse(this.land.leavesEyesFree(position, WIDTH, EYE_HEIGHT), () -> "in " + block);
        }
        this.world.set(eyes, state(Blocks.AIR));
        this.world.unload(eyes);
        assertFalse(this.land.leavesEyesFree(position, WIDTH, EYE_HEIGHT), "in a chunk that isn't loaded");
    }

    private static BlockState state(Block block) {
        return block.defaultBlockState();
    }

    /** On both sides of zero, and far out, where coordinates are rounded most. */
    private static BlockPos randomBlock(Random random) {
        int far = random.nextInt(4) == 0 ? 29_000_000 : 0;
        return new BlockPos(random.nextInt(-20, 20) - far, random.nextInt(-20, 20), random.nextInt(-20, 20) + far);
    }

    private static double offset(Random random, double[] edges) {
        return random.nextBoolean() ? random.nextDouble() : edges[random.nextInt(edges.length)];
    }

    private static double move(Random random, double[] moves) {
        return random.nextBoolean() ? random.nextDouble(-1.0, 1.0) : moves[random.nextInt(moves.length)];
    }

    /** The blocks of {@code EntityFluidInteraction.update} with {@code Entity.getFluidInteractionBox}. */
    private static Iterable<BlockPos> fluidsSearched(AABB entity) {
        AABB box = entity.deflate(0.001);
        return BlockPos.betweenClosed(Mth.floor(box.minX), Mth.floor(box.minY), Mth.floor(box.minZ),
                Mth.ceil(box.maxX) - 1, Mth.ceil(box.maxY) - 1, Mth.ceil(box.maxZ) - 1);
    }

    /** {@code CollisionGetter.findSupportingBlock} with the box of {@code Entity.checkSupportingBlock}. */
    private @Nullable BlockPos vanillaSupport(Vec3 position) {
        AABB box = EntityDimensions.scalable(WIDTH, HEIGHT).makeBoundingBox(position);
        AABB searched = new AABB(box.minX, box.minY - 1.0E-6, box.minZ, box.maxX, box.minY, box.maxZ);
        BlockCollisions<BlockPos> collisions = new BlockCollisions<>(this.world, CollisionContext.empty(), searched,
                false, (pos, _) -> pos);
        BlockPos nearest = null;
        double nearestDistance = Double.MAX_VALUE;
        while (collisions.hasNext()) {
            BlockPos pos = collisions.next();
            double distance = pos.distToCenterSqr(position);
            if (distance < nearestDistance
                    || distance == nearestDistance && (nearest == null || nearest.compareTo(pos) < 0)) {
                nearest = pos.immutable();
                nearestDistance = distance;
            }
        }
        return nearest;
    }

    /** Air, but for the blocks that are set. Without block entities: what moves has the shape it has without one. */
    private static final class World implements CollisionGetter {
        private final Map<BlockPos, BlockState> blocks = new HashMap<>();
        private final Set<BlockPos> unloaded = new HashSet<>();

        /** What {@link #stateId} was asked for. */
        private final Set<BlockPos> asked = new HashSet<>();

        private void set(BlockPos pos, BlockState state) {
            this.blocks.put(pos.immutable(), state);
        }

        private void unload(BlockPos pos) {
            this.unloaded.add(pos);
        }

        private void clear() {
            this.blocks.clear();
        }

        private int stateId(int x, int y, int z) {
            BlockPos pos = new BlockPos(x, y, z);
            this.asked.add(pos);
            return this.unloaded.contains(pos) ? DryLand.MISSING : Block.getId(this.getBlockState(pos));
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return this.blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return this.getBlockState(pos).getFluidState();
        }

        @Override
        public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockGetter getChunkForCollisions(int chunkX, int chunkZ) {
            return this;
        }

        @Override
        public WorldBorder getWorldBorder() {
            throw new UnsupportedOperationException("a search for blocks asks for no border");
        }

        @Override
        public List<VoxelShape> getEntityCollisions(@Nullable Entity source, AABB box) {
            return List.of();
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinY() {
            return -64;
        }
    }
}
