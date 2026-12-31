package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityFluidInteraction;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Differential parity checks for entity hot-path mixins: {@code Entity.isInWall}, {@code Entity.checkInsideBlocks},
 * {@code EntityFluidInteraction.getFluidHeight} and {@code LivingEntity.hasLineOfSight} against vanilla's own methods
 * ({@link Fixtures#withVanillaPaths}).
 */
final class EntityFastPathChecks {
    private static final ChunkPos CHUNK = new ChunkPos(40, -40);
    private static final BlockPos ORIGIN = CHUNK.getMiddleBlockPosition(150);
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private static final BlockState BOTTOM_SLAB =
            Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);

    private static final BlockState TOP_SLAB =
            Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP);

    private static final Method CHECK_INSIDE_BLOCKS = Reflection.method(Entity.class, "checkInsideBlocks", List.class,
            InsideBlockEffectApplier.StepBasedCollector.class);

    private static final Field VISITED_BLOCKS = Reflection.field(Entity.class, "visitedBlocks");
    private static final Field STUCK_SPEED = Reflection.field(Entity.class, "stuckSpeedMultiplier");
    private static final Field FLUID_INTERACTION = Reflection.field(Entity.class, "fluidInteraction");

    /** Notes in order which blocks act on an entity and at which step of its movement. */
    private static final class Touches extends InsideBlockEffectApplier.StepBasedCollector {
        private final List<String> seen = new ArrayList<>();

        private Touches(Entity entity) {
            Reflection.set(VISITED_BLOCKS, entity, new LongOpenHashSet() {
                @Override
                public boolean add(long pos) {
                    boolean isNew = super.add(pos);
                    if (isNew) {
                        Touches.this.seen.add(BlockPos.of(pos).toShortString());
                    }
                    return isNew;
                }
            });
        }

        @Override
        public void advanceStep(int step) {
            this.seen.add("step " + step);
            super.advanceStep(step);
        }
    }

    private final ServerLevel level;

    EntityFastPathChecks(ServerLevel level) {
        this.level = level;
    }

    void run() {
        this.level.setChunkForced(CHUNK.x(), CHUNK.z(), true);
        this.level.getChunk(CHUNK.x(), CHUNK.z());
        try {
            this.checkIsInWall();
            this.checkInsideBlocks();
            this.checkFluidHeights();
            this.checkLineOfSight();
        } finally {
            for (BlockPos pos : BlockPos.betweenClosed(ORIGIN.offset(-4, -3, -4), ORIGIN.offset(4, 3, 4))) {
                this.level.setBlock(pos, AIR, Block.UPDATE_CLIENTS);
            }
            this.level.setChunkForced(CHUNK.x(), CHUNK.z(), false);
        }
    }

    /** Puts blocks drawn from these around the origin, so far to each side and so far up and down. */
    private void fill(int radius, int height, List<BlockState> palette, SplittableRandom random) {
        for (BlockPos pos : BlockPos.betweenClosed(ORIGIN.offset(-radius, -height, -radius),
                ORIGIN.offset(radius, height, radius))) {
            this.level.setBlock(pos, palette.get(random.nextInt(palette.size())), Block.UPDATE_CLIENTS);
        }
    }

    private void checkIsInWall() {
        List<BlockState> palette = List.of(AIR, AIR, Blocks.STONE.defaultBlockState(),
                Blocks.GLASS.defaultBlockState(), Blocks.SOUL_SAND.defaultBlockState(),
                Blocks.MUD.defaultBlockState(), BOTTOM_SLAB, TOP_SLAB, Blocks.OAK_STAIRS.defaultBlockState(),
                Blocks.OAK_LEAVES.defaultBlockState());
        List<Entity> entities = List.of(Fixtures.create(this.level, EntityTypes.ZOMBIE),
                Fixtures.create(this.level, EntityTypes.IRON_GOLEM), Fixtures.create(this.level, EntityTypes.CHICKEN));

        SplittableRandom random = new SplittableRandom(26);
        int inWall = 0;
        int cases = 0;
        for (int round = 0; round < 150; round++) {
            this.placeWalls(palette, random);
            for (Entity entity : entities) {
                for (int sample = 0; sample < 12; sample++) {
                    double eyeY = sample % 3 == 0
                            ? ORIGIN.getY() + random.nextInt(3) * 0.5
                            : ORIGIN.getY() - 0.25 + random.nextDouble() * 1.5;
                    entity.setPos(eyeCoordinate(ORIGIN.getX(), sample, random), eyeY - entity.getEyeHeight(),
                            eyeCoordinate(ORIGIN.getZ(), sample, random));
                    entity.noPhysics = sample == 11;
                    boolean expected = Fixtures.withVanillaPaths(entity::isInWall);
                    check(entity.isInWall() == expected, () -> "isInWall " + entity.getType() + " at "
                            + entity.position() + " (eye " + entity.getEyeY() + ", noPhysics " + entity.noPhysics
                            + ") was " + !expected + ", vanilla " + expected);
                    cases++;
                    if (expected) {
                        inWall++;
                    }
                }
            }
        }

        check(inWall > 0 && inWall < cases, "isInWall fixtures need both outcomes: " + inWall + " of " + cases);
    }

    private void placeWalls(List<BlockState> palette, SplittableRandom random) {
        Map<BlockPos, BlockState> placed = new HashMap<>();
        for (BlockPos pos : BlockPos.betweenClosed(ORIGIN.offset(-2, -1, -2), ORIGIN.offset(2, 1, 2))) {
            BlockState state = palette.get(random.nextInt(palette.size()));
            this.level.setBlock(pos, state, Block.UPDATE_CLIENTS);
            placed.put(pos.immutable(), state);
        }
        for (BlockPos pos : placed.keySet()) {
            check(this.level.getBlockState(pos) == placed.get(pos),
                    () -> "fixture block at " + pos + " was not placed");
        }
    }

    /** Eyes inside the middle block and on its faces and edges, so boxes straddle block boundaries. */
    private static double eyeCoordinate(int base, int sample, SplittableRandom random) {
        return sample % 4 == 0 ? base + random.nextInt(3) * 0.5 : base - 0.5 + random.nextDouble() * 2;
    }

    private void checkInsideBlocks() {
        List<BlockState> palette = List.of(AIR, AIR, AIR, Blocks.COBWEB.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), Blocks.POWDER_SNOW.defaultBlockState(),
                Blocks.SWEET_BERRY_BUSH.defaultBlockState(), Blocks.HONEY_BLOCK.defaultBlockState(),
                Blocks.SOUL_SAND.defaultBlockState(), BOTTOM_SLAB, Blocks.CAULDRON.defaultBlockState(),
                Blocks.STONE.defaultBlockState());
        List<EntityType<?>> types =
                List.of(EntityTypes.ZOMBIE, EntityTypes.CHICKEN, EntityTypes.IRON_GOLEM, EntityTypes.SHULKER);

        SplittableRandom random = new SplittableRandom(2631);
        int hitEffects = 0;
        int cases = 0;
        for (int round = 0; round < 40; round++) {
            this.fill(4, 2, round == 0 ? List.of(AIR) : palette, random);
            for (EntityType<?> type : types) {
                for (int sample = 0; sample < 8; sample++) {
                    Vec3 from = new Vec3(ORIGIN.getX() - 1.5 + random.nextDouble() * 3,
                            ORIGIN.getY() - 0.5 + random.nextDouble() * 1.5,
                            ORIGIN.getZ() - 1.5 + random.nextDouble() * 3);
                    if (this.isAffectedByBlocks(type, sample, from, moveOf(sample, random))) {
                        hitEffects++;
                    }
                    cases++;
                }
            }
        }

        check(hitEffects > 0,
                "checkInsideBlocks fixture never triggered an inside-block effect across " + cases + " cases");
    }

    private static Vec3 moveOf(int sample, SplittableRandom random) {
        return switch (sample) {
            // Stationary / sub-epsilon (Case A)
            case 0 -> new Vec3(0, 0, 0);
            case 1 -> new Vec3(1.0E-6, -1.0E-6, 1.0E-6);
            // Small move within same block bounds (Case B)
            case 2 -> new Vec3(0.03, 0, -0.02);
            // Axis-aligned negative boundary hit
            case 3 -> new Vec3(-0.35, 0, 0);
            // Diagonal across block boundary (Case C)
            case 4 -> new Vec3(0.85, 0.35, -0.75);
            // Fast >1 block move (movedFar = true)
            case 5 -> new Vec3(2.4, -0.8, 1.9);
            // Fast multi-step move exceeding 16 steps when combined
            case 6 -> new Vec3(-3.2, 0.6, -2.7);
            default -> new Vec3(random.nextDouble(-1.8, 1.8), random.nextDouble(-1, 1),
                    random.nextDouble(-1.8, 1.8));
        };
    }

    /** Whether the blocks on its way slowed the entity down or are powder snow. Vanilla must say the same. */
    private boolean isAffectedByBlocks(EntityType<?> type, int sample, Vec3 from, Vec3 move) {
        Vec3 to = from.add(move);
        Entity.Movement movement =
                sample % 2 == 0 ? new Entity.Movement(from, to, move) : new Entity.Movement(from, to);
        Entity actual = Fixtures.create(this.level, type);
        Entity expected = Fixtures.create(this.level, type);
        actual.setPos(to);
        expected.setPos(to);
        Touches actualTouches = new Touches(actual);
        Touches expectedTouches = new Touches(expected);
        Reflection.call(CHECK_INSIDE_BLOCKS, actual, List.of(movement), actualTouches);
        Fixtures.withVanillaPaths(() ->
                Reflection.call(CHECK_INSIDE_BLOCKS, expected, List.of(movement), expectedTouches));
        actualTouches.applyAndClear(actual);
        expectedTouches.applyAndClear(expected);

        String where = " mismatch for " + type + " sample=" + sample + " from=" + from + " to=" + to + ": actual=";
        check(actualTouches.seen.equals(expectedTouches.seen), "checkInsideBlocks blocks" + where
                + actualTouches.seen + " expected=" + expectedTouches.seen);
        check(actual.isInPowderSnow == expected.isInPowderSnow, "checkInsideBlocks isInPowderSnow" + where
                + actual.isInPowderSnow + " expected=" + expected.isInPowderSnow);
        check(actual.getRemainingFireTicks() == expected.getRemainingFireTicks(), "checkInsideBlocks fireTicks" + where
                + actual.getRemainingFireTicks() + " expected=" + expected.getRemainingFireTicks());
        Vec3 actualStuck = Reflection.get(STUCK_SPEED, actual);
        Vec3 expectedStuck = Reflection.get(STUCK_SPEED, expected);
        check(actualStuck.equals(expectedStuck), "checkInsideBlocks stuckSpeed" + where
                + actualStuck + " expected=" + expectedStuck);
        check(actual.fallDistance == expected.fallDistance, "checkInsideBlocks fallDistance" + where
                + actual.fallDistance + " expected=" + expected.fallDistance);
        return actual.isInPowderSnow || !actualStuck.equals(Vec3.ZERO);
    }

    /**
     * Fluid heights after vanilla's own {@code update}, read through the indexed scan and vanilla's. Entities keep
     * their interaction across rounds, so tracker lists carry several fluids (still and flowing water are separate
     * trackers) and trackers reset to zero height, in vanilla's order.
     */
    private void checkFluidHeights() {
        List<BlockState> palette = List.of(AIR, AIR, AIR, Blocks.STONE.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 3),
                Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 7),
                Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 8), Blocks.LAVA.defaultBlockState(),
                Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 4),
                Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.WATERLOGGED, true));
        List<Entity> entities = List.of(Fixtures.create(this.level, EntityTypes.ZOMBIE),
                Fixtures.create(this.level, EntityTypes.CHICKEN), Fixtures.create(this.level, EntityTypes.IRON_GOLEM));

        SplittableRandom random = new SplittableRandom(2634);
        int inWater = 0;
        int inLava = 0;
        int cases = 0;
        for (int round = 0; round < 40; round++) {
            this.fill(2, 1, round == 0 ? List.of(AIR) : palette, random);
            for (Entity entity : entities) {
                for (int sample = 0; sample < 10; sample++) {
                    entity.setPos(ORIGIN.getX() - 1 + random.nextDouble() * 3,
                            ORIGIN.getY() - 1.5 + random.nextDouble() * 2,
                            ORIGIN.getZ() - 1 + random.nextDouble() * 3);
                    compareFluids(entity, round, sample);
                    if (entity.getFluidHeight(FluidTags.WATER) > 0) {
                        inWater++;
                    }
                    if (entity.getFluidHeight(FluidTags.LAVA) > 0) {
                        inLava++;
                    }
                    cases++;
                }
            }
        }

        check(inWater > 0 && inLava > 0 && inWater + inLava < cases, "fluid height fixtures need water (" + inWater
                + "), lava (" + inLava + ") and dry cases of " + cases);
    }

    private static void compareFluids(Entity entity, int round, int sample) {
        EntityFluidInteraction interaction = Reflection.get(FLUID_INTERACTION, entity);
        interaction.update(entity, sample % 2 == 0);
        for (TagKey<Fluid> tag : List.of(FluidTags.WATER, FluidTags.LAVA, FluidTags.ENTITY_FLOATABLE)) {
            double expected = Fixtures.withVanillaPaths(() -> entity.getFluidHeight(tag));
            double actual = entity.getFluidHeight(tag);
            check(actual == expected, () -> "getFluidHeight(" + tag.location() + ") " + entity.getType() + " at "
                    + entity.position() + " round=" + round + " sample=" + sample + " was " + actual + ", vanilla "
                    + expected);
            check(interaction.isInFluid(tag) == Fixtures.withVanillaPaths(() -> interaction.isInFluid(tag)),
                    () -> "isInFluid(" + tag.location() + ") " + entity.getType() + " at " + entity.position()
                            + " differs from vanilla");
        }
    }

    private void checkLineOfSight() {
        List<BlockState> palette = List.of(AIR, AIR, AIR, AIR, Blocks.STONE.defaultBlockState(),
                Blocks.GLASS.defaultBlockState(), BOTTOM_SLAB, TOP_SLAB, Blocks.OAK_STAIRS.defaultBlockState(),
                Blocks.OAK_FENCE.defaultBlockState(), Blocks.SHORT_GRASS.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), Blocks.SCAFFOLDING.defaultBlockState(),
                Blocks.CAULDRON.defaultBlockState());
        List<ClipContext.Block> blockModes =
                List.of(ClipContext.Block.COLLIDER, ClipContext.Block.VISUAL, ClipContext.Block.OUTLINE);

        LivingEntity viewer = Fixtures.create(this.level, EntityTypes.ZOMBIE);
        LivingEntity target = Fixtures.create(this.level, EntityTypes.VILLAGER);
        SplittableRandom random = new SplittableRandom(2633);
        int clear = 0;
        int blocked = 0;
        for (int round = 0; round < 25; round++) {
            this.fill(4, 2, round == 0 ? List.of(AIR) : palette, random);
            for (int sample = 0; sample < 30; sample++) {
                viewer.setPos(ORIGIN.getX() + random.nextDouble(-4.5, 5.5), ORIGIN.getY() + random.nextDouble(-2, 2.5),
                        ORIGIN.getZ() + random.nextDouble(-4.5, 5.5));
                Vec3 from = viewer.getEyePosition();
                Vec3 to = targetOf(sample, from, random);
                target.setPos(to.x, to.y - target.getEyeHeight(), to.z);

                ClipContext.Block blockMode = blockModes.get(sample % blockModes.size());
                boolean expected = Fixtures.withVanillaPaths(() ->
                        viewer.hasLineOfSight(target, blockMode, ClipContext.Fluid.NONE, to.y));
                boolean actual = viewer.hasLineOfSight(target, blockMode, ClipContext.Fluid.NONE, to.y);
                check(actual == expected, "hasLineOfSight mismatch round=" + round + " sample=" + sample + " block="
                        + blockMode + " from=" + from + " to=" + to + ": actual=" + actual
                        + " expected=" + expected);
                if (expected) {
                    clear++;
                } else {
                    blocked++;
                }
            }
        }

        check(clear > 50 && blocked > 50, "hasLineOfSight fixtures need both clear (" + clear + ") and blocked ("
                + blocked + ") outcomes");
    }

    /** Where the target's eyes are, for a viewer whose eyes are there. */
    private static Vec3 targetOf(int sample, Vec3 from, SplittableRandom random) {
        return switch (sample) {
            // Identical eye positions
            case 0 -> from;
            // Sub-epsilon distance
            case 1 -> from.add(1.0E-5, 0, 0);
            // Over 128-block distance limit
            case 2 -> from.add(129, 0, 0);
            // Axis-aligned face grazing ray
            case 3 -> new Vec3(ORIGIN.getX() + 4, ORIGIN.getY(), ORIGIN.getZ());
            default -> new Vec3(ORIGIN.getX() + random.nextDouble(-4.5, 5.5), ORIGIN.getY() + random.nextDouble(-2, 3),
                    ORIGIN.getZ() + random.nextDouble(-4.5, 5.5));
        };
    }
}
