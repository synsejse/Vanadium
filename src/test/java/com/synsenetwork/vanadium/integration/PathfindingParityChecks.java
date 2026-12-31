package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.navigation.WalkScratch;
import net.caffeinemc.mods.lithium.common.ai.pathing.PathNodeCache;
import net.fabricmc.fabric.api.registry.LandPathTypeRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Differential parity checks for Vanadium's exact pathfinding fast paths.
 *
 * <p>Builds an obstacle course straddling chunk boundaries ({@code x = 4095|4096}, negative/positive {@code z = -1|0})
 * and a section Y seam ({@code y = 79|80}) with doors, fences, rails, slabs, stairs, trapdoors, honey, water, lava,
 * cactus, fire, gaps and sealed barriers, then compares Vanadium's fast {@code PathFinder} + {@code WalkNodeEvaluator}
 * across adult villagers (1×2×1), baby villagers (1×1×1) and iron golems (2×3×2) for reached, partial, unreachable,
 * single-target and multi-target queries, fixed and seeded random ones, against the same server with {@code fastPaths}
 * off ({@link Fixtures#withVanillaPaths}: vanilla's own methods with Lithium's mixins). Last come path types that a mod
 * registers with Fabric.
 */
final class PathfindingParityChecks {
    private static final Field SCRATCH = Reflection.field(WalkScratch.class, "LOCAL");
    private static final Field GENERATION = Reflection.field(WalkScratch.class, "generation");

    /** The middle of the arena, on its floor. Chunks meet to the west and to the north of it, and sections below. */
    private static final BlockPos ORIGIN = new BlockPos(4096, 80, 0);

    /** How far the arena goes from there in x and z. */
    private static final int RADIUS = 16;
    private static final int RANDOM_QUERIES = 240;

    /** One search for a path. */
    private record Query(String name, Mob mob, BlockPos start, Set<BlockPos> targets, float maxPathLength,
                         int reachRange, int budget) {
    }

    /** Counts the path types that the fast path leaves to Fabric and vanilla. */
    private static final class CountingContext extends PathfindingContext {
        private int asked;

        private CountingContext(PathNavigationRegion level, Mob mob) {
            super(level, mob);
        }

        @Override
        public PathType getPathTypeFromState(int x, int y, int z) {
            this.asked++;
            return super.getPathTypeFromState(x, y, z);
        }
    }

    private final ServerLevel level;
    private final Villager adult;
    private final Villager baby;
    private final IronGolem golem;
    private final List<Mob> mobs;

    PathfindingParityChecks(ServerLevel level) {
        this.level = level;
        this.adult = this.create(EntityTypes.VILLAGER);
        this.baby = this.create(EntityTypes.VILLAGER);
        this.baby.setBaby(true);
        this.golem = this.create(EntityTypes.IRON_GOLEM);
        this.mobs = List.of(this.adult, this.baby, this.golem);
    }

    private <T extends Mob> T create(EntityType<T> type) {
        return Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
    }

    void run() {
        this.buildArena();
        place(this.adult, -10.5, -10.5);
        place(this.baby, -10.5, -8.5);
        place(this.golem, -9.5, -6.5);
        for (Mob mob : this.mobs) {
            mob.setOnGround(true);
        }
        for (Villager villager : List.of(this.adult, this.baby)) {
            villager.getNavigation().setCanOpenDoors(true);
            villager.getNavigation().setCanFloat(true);
        }

        PathNavigationRegion region =
                new PathNavigationRegion(this.level, ORIGIN.offset(-32, -16, -32), ORIGIN.offset(32, 16, 32));
        int typeChecks = this.checkPathTypes(region);
        int mobTypeChecks = this.checkPathTypesOfMobs(region);
        List<Query> queries = this.fixedQueries();
        this.checkFixedQueries(queries);
        int reached = this.checkRandomQueries();
        this.checkOption(region, queries.getFirst());
        this.checkDebugCapture(region);
        this.checkPathTypesOfMods(region);

        boolean isFlatSafe = PathNodeCache.isSectionSafeAsNeighbor(this.level.getChunk(0, 0).getSection(0));
        check(isFlatSafe, "flat spawn section was falsely marked unsafe as a pathfinding neighbor");
        System.out.println("PATHFINDING_PARITY_CHECKS_PASSED typeChecks=" + typeChecks + " mobTypeChecks="
                + mobTypeChecks + " queries=" + queries.size() + " randomQueries=" + RANDOM_QUERIES
                + " randomReached=" + reached + " flatSafe=" + isFlatSafe);
    }

    private void buildArena() {
        // Clear volume and place solid floor at y = -1 across chunks.
        for (int x = -RADIUS; x <= RADIUS; x++) {
            for (int z = -RADIUS; z <= RADIUS; z++) {
                this.set(x, -2, z, Blocks.STONE);
                this.set(x, -1, z, Blocks.GRASS_BLOCK);
                for (int y = 0; y <= 5; y++) {
                    this.set(x, y, z, Blocks.AIR);
                }
            }
        }

        // Wall along chunk seam x = 0 with a wooden door (closed) at z = 0, open door at z = 2, fence at z = -1..-3.
        for (int z = -6; z <= 6; z++) {
            this.set(0, 0, z, Blocks.COBBLESTONE);
            this.set(0, 1, z, Blocks.COBBLESTONE);
        }
        this.set(0, 0, 0, Blocks.OAK_DOOR);
        this.set(0, 1, 0, Blocks.AIR);
        this.set(0, 0, 2, Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true));
        this.set(0, 1, 2, Blocks.AIR);
        for (int z = -3; z <= -1; z++) {
            this.set(0, 0, z, Blocks.OAK_FENCE);
            this.set(0, 1, z, Blocks.AIR);
        }

        // Hazards straddling chunk seam (-1, 0): water, lava, cactus on sand, fire on netherrack.
        this.set(-1, -1, 4, Blocks.WATER);
        this.set(0, -1, 5, Blocks.LAVA);
        this.set(-1, -1, 6, Blocks.SAND);
        this.set(-1, 0, 6, Blocks.CACTUS);
        this.set(0, -1, 3, Blocks.NETHERRACK);
        this.set(0, 0, 3, Blocks.FIRE);

        // Rails and honey along z = -4.
        this.set(-2, 0, -4, Blocks.RAIL);
        this.set(-1, -1, -4, Blocks.HONEY_BLOCK);
        this.set(1, 0, -4, Blocks.OAK_TRAPDOOR);

        // Elevated platform with slabs and stairs along z = 8 (crosses section Y seam y = 79 -> 80).
        this.set(2, 0, 8, Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM));
        for (int x = 3; x <= 10; x++) {
            for (int z = 7; z <= 9; z++) {
                this.set(x, 0, z, Blocks.STONE);
            }
        }

        // Sealed 3x3 enclosure around (10, 0, -10) for partial/budget-exhaustion tests.
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (Math.abs(dx) != 2 && Math.abs(dz) != 2) {
                    continue;
                }

                for (int y = 0; y <= 2; y++) {
                    this.set(10 + dx, y, -10 + dz, Blocks.BARRIER);
                }
            }
        }
    }

    private void set(int x, int y, int z, Block block) {
        this.set(x, y, z, block.defaultBlockState());
    }

    /** Places a block at so many blocks from the arena's middle. */
    private void set(int x, int y, int z, BlockState state) {
        this.level.setBlock(at(x, y, z), state, Block.UPDATE_CLIENTS);
    }

    private static BlockPos at(int x, int y, int z) {
        return ORIGIN.offset(x, y, z);
    }

    private static void place(Mob mob, double x, double z) {
        mob.setPos(ORIGIN.getX() + x, ORIGIN.getY(), ORIGIN.getZ() + z);
    }

    /**
     * Ensures chunk-seam and section-seam path types match vanilla at every single block in the arena. Returns how many
     * it has compared.
     */
    private int checkPathTypes(PathNavigationRegion region) {
        PathfindingContext context = new PathfindingContext(region, this.adult);
        WalkNodeEvaluator evaluator = evaluator(true);
        evaluator.prepare(region, this.adult);
        List<BlockPos> blocks = blocks(-2, 3);
        for (BlockPos pos : blocks) {
            PathType actual = evaluator.getPathType(context, pos.getX(), pos.getY(), pos.getZ());
            PathType vanilla = Fixtures.withVanillaPaths(() ->
                    evaluator.getPathType(context, pos.getX(), pos.getY(), pos.getZ()));
            check(actual == vanilla, () -> "PathType mismatch at (" + pos.toShortString() + "): vanilla=" + vanilla
                    + " actual=" + actual);
        }
        evaluator.done();
        return blocks.size();
    }

    /**
     * The type of each mob's whole footprint, with the search's malus table loaded and without it. Returns how many it
     * has compared.
     */
    private int checkPathTypesOfMobs(PathNavigationRegion region) {
        List<BlockPos> blocks = blocks(-1, 2);
        for (Mob mob : this.mobs) {
            WalkNodeEvaluator evaluator = evaluator(mob != this.golem);
            evaluator.prepare(region, mob);
            PathfindingContext context = new PathfindingContext(region, mob);
            for (BlockPos pos : blocks) {
                PathType actual = evaluator.getPathTypeOfMob(context, pos.getX(), pos.getY(), pos.getZ(), mob);
                PathType vanilla = Fixtures.withVanillaPaths(() ->
                        evaluator.getPathTypeOfMob(context, pos.getX(), pos.getY(), pos.getZ(), mob));
                check(actual == vanilla, () -> mob.getType() + " footprint type at (" + pos.toShortString()
                        + "): vanilla=" + vanilla + " actual=" + actual);
            }
            evaluator.done();
        }
        return this.mobs.size() * blocks.size();
    }

    /** The arena's blocks between two heights over its floor, one column after the other. */
    private static List<BlockPos> blocks(int minY, int maxY) {
        List<BlockPos> blocks = new ArrayList<>();
        for (int x = -RADIUS; x <= RADIUS; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = -RADIUS; z <= RADIUS; z++) {
                    blocks.add(at(x, y, z));
                }
            }
        }
        return blocks;
    }

    /** Full A* path parity across mob sizes, single/multi targets, reached/partial/budget-exhausted cases. */
    private List<Query> fixedQueries() {
        return List.of(
                // Reached across chunk seam + doors + stairs + slabs + hazards.
                new Query("adult-cross-seam", this.adult, at(-10, 0, -10), targets(at(10, 0, 10)), 48, 0, 768),
                // Reached across open/closed doors and fence detour.
                new Query("adult-door-detour", this.adult, at(-6, 0, -1), targets(at(6, 0, 1)), 48, 0, 768),
                // Near water/lava/cactus/fire hazards right across a chunk boundary (x = -1 | 0).
                new Query("adult-hazard-seam", this.adult, at(-4, 0, 4), targets(at(4, 0, 4)), 48, 0, 768),
                // Sealed barrier target (exhausted budget / partial path, the same shape as brawl600's tail).
                new Query("adult-sealed-partial", this.adult, at(-10, 0, -10), targets(at(10, 0, -10)), 48, 0, 768),
                // Multi-target POI query with symmetric ties.
                new Query("adult-multi-target", this.adult, at(-2, 0, -2),
                        targets(at(6, 0, -2), at(-2, 0, 6), at(8, 0, 8)), 48, 1, 768),
                // Multi-target all unreachable (partial ranking tie-breaking).
                new Query("adult-multi-unreachable", this.adult, at(-10, 0, -10),
                        targets(at(10, 0, -10), at(10, 0, -8)), 48, 1, 128),
                // Baby villager (1x1x1 fast path).
                new Query("baby-cross-seam", this.baby, at(-10, 0, -8), targets(at(10, 0, 10)), 48, 0, 768),
                // Iron golem (2x3x2 large-mob bitmask path + BIG_MOBS_CLOSE_TO_DANGER).
                new Query("golem-large-mob", this.golem, at(-9, 0, -6), targets(at(8, 0, 8)), 32, 0, 512),
                // Step-up onto slab/stairs and down a drop.
                new Query("adult-vertical", this.adult, at(-8, 0, 8), targets(at(8, 1, 8)), 48, 0, 768),
                // Rail and honey obstacle.
                new Query("adult-rail-honey", this.adult, at(-8, 0, -4), targets(at(8, 0, -4)), 48, 0, 768));
    }

    /** In this order, which can decide between targets that are equally good. */
    private static Set<BlockPos> targets(BlockPos... targets) {
        return new LinkedHashSet<>(List.of(targets));
    }

    private void checkFixedQueries(List<Query> queries) {
        List<@Nullable Path> found = new ArrayList<>();
        List<@Nullable Path> expected = new ArrayList<>();
        for (Query query : queries) {
            query.mob.setPos(Vec3.atBottomCenterOf(query.start));
            query.mob.setOnGround(true);
            PathNavigationRegion region = this.regionAround(query.start);
            boolean opensDoorsAndFloats = query.mob != this.golem;
            Path actual = findPath(region, query, opensDoorsAndFloats);
            Path vanilla = Fixtures.withVanillaPaths(() -> findPath(region, query, opensDoorsAndFloats));
            assertPathsEqual(query.name, vanilla, actual);
            found.add(actual);
            expected.add(vanilla);
        }

        // Recheck every earlier returned Path AFTER later searches reused the same thread's node pool.
        for (int i = 0; i < queries.size(); i++) {
            assertPathsEqual(queries.get(i).name + "-post-reuse", expected.get(i), found.get(i));
        }
    }

    /**
     * Seeded random queries over the whole arena against vanilla's own search. Returns how many of them reached a
     * target.
     */
    private int checkRandomQueries() {
        SplittableRandom random = new SplittableRandom(2634);
        int reached = 0;
        for (int i = 0; i < RANDOM_QUERIES; i++) {
            Query query = randomQuery("random-" + i, this.mobs.get(i % this.mobs.size()), random);
            query.mob.setPos(Vec3.atBottomCenterOf(query.start));
            query.mob.setOnGround(i % 4 != 0);
            PathNavigationRegion region = this.regionAround(query.start);
            boolean opensDoorsAndFloats = i % 5 != 0;
            Path actual = findPath(region, query, opensDoorsAndFloats);
            assertPathsEqual(query.name,
                    Fixtures.withVanillaPaths(() -> findPath(region, query, opensDoorsAndFloats)), actual);
            if (actual != null && actual.canReach()) {
                reached++;
            }
        }
        check(reached >= 1 && reached < RANDOM_QUERIES, "random queries need reached and partial paths: " + reached
                + " of " + RANDOM_QUERIES + " reached");
        return reached;
    }

    private static Query randomQuery(String name, Mob mob, SplittableRandom random) {
        BlockPos start = randomBlock(random);
        Set<BlockPos> targets = new HashSet<>();
        int moreTargets = random.nextInt(0, 3);
        for (int i = 0; i <= moreTargets; i++) {
            targets.add(randomBlock(random));
        }
        return new Query(name, mob, start, targets, random.nextInt(8, 49), random.nextInt(0, 3),
                random.nextInt(32, 513));
    }

    private static BlockPos randomBlock(SplittableRandom random) {
        return at(random.nextInt(-14, 15), random.nextInt(0, 2), random.nextInt(-14, 15));
    }

    private PathNavigationRegion regionAround(BlockPos start) {
        return new PathNavigationRegion(this.level, start.offset(-56, -56, -56), start.offset(56, 56, 56));
    }

    private static @Nullable Path findPath(PathNavigationRegion region, Query query, boolean opensDoorsAndFloats) {
        return new PathFinder(evaluator(opensDoorsAndFloats), query.budget)
                .findPath(region, query.mob, query.targets, query.maxPathLength, query.reachRange, 1);
    }

    private static WalkNodeEvaluator evaluator(boolean opensDoorsAndFloats) {
        WalkNodeEvaluator evaluator = new WalkNodeEvaluator();
        evaluator.setCanPassDoors(true);
        evaluator.setCanOpenDoors(opensDoorsAndFloats);
        evaluator.setCanFloat(opensDoorsAndFloats);
        return evaluator;
    }

    private static void assertPathsEqual(String name, @Nullable Path expected, @Nullable Path actual) {
        if (expected == null || actual == null) {
            check(expected == actual, name + ": null mismatch expected=" + expected + " actual=" + actual);
            return;
        }

        check(actual.canReach() == expected.canReach(),
                name + ": canReach expected=" + expected.canReach() + " actual=" + actual.canReach());
        check(actual.getTarget().equals(expected.getTarget()),
                name + ": target expected=" + expected.getTarget() + " actual=" + actual.getTarget());
        check(actual.getNodeCount() == expected.getNodeCount(), () -> name + ": nodeCount expected="
                + expected.getNodeCount() + " actual=" + actual.getNodeCount() + "\nexpected=" + describe(expected)
                + "\nactual=" + describe(actual));
        check(actual.getDistToTarget() == expected.getDistToTarget(), name + ": distToTarget expected="
                + expected.getDistToTarget() + " actual=" + actual.getDistToTarget());
        for (int i = 0; i < expected.getNodeCount(); i++) {
            Node wanted = expected.getNode(i);
            Node found = actual.getNode(i);
            boolean isSame = wanted.x == found.x && wanted.y == found.y && wanted.z == found.z
                    && wanted.type == found.type && wanted.costMalus == found.costMalus;
            int index = i;
            check(isSame, () -> name + ": node[" + index + "] mismatch expected=" + describe(wanted) + " actual="
                    + describe(found));
        }
    }

    private static String describe(Path path) {
        List<String> nodes = new ArrayList<>();
        for (int i = 0; i < path.getNodeCount(); i++) {
            nodes.add(describe(path.getNode(i)));
        }
        return String.join(" -> ", nodes);
    }

    private static String describe(Node node) {
        return "(" + node.x + "," + node.y + "," + node.z + "," + node.type + "," + node.costMalus + ")";
    }

    /** The option decides which search runs: only the fast one borrows this thread's scratch tables. */
    private void checkOption(PathNavigationRegion region, Query probe) {
        probe.mob.setPos(Vec3.atBottomCenterOf(probe.start));
        int generation = scratchGeneration();
        Fixtures.withVanillaPaths(() -> findPath(region, probe, true));
        check(scratchGeneration() == generation, "a search with fastPaths off used the fast path's scratch tables");
        findPath(region, probe, true);
        check(scratchGeneration() == generation + 1,
                "a search with fastPaths on did not use the fast path's scratch tables");
    }

    /** The generation of the server thread's {@link WalkScratch}, which each fast search bumps once. */
    private static int scratchGeneration() {
        ThreadLocal<WalkScratch> scratch = Reflection.get(SCRATCH, null);
        return Reflection.get(GENERATION, scratch.get());
    }

    /** Debug capture works cleanly as well. */
    private void checkDebugCapture(PathNavigationRegion region) {
        place(this.adult, -10.5, -10.5);
        PathFinder finder = new PathFinder(evaluator(true), 256);
        finder.setCaptureDebug(() -> true);
        Path path = finder.findPath(region, this.adult, Set.of(at(4, 0, 4)), 48, 0, 1);
        check(path != null && path.debugData() != null, "debug path missing debug data");
    }

    /**
     * A block's type from another mod counts, also one that Lithium's cache can't know because it depends on the place,
     * and no other block loses the fast path for it.
     */
    private void checkPathTypesOfMods(PathNavigationRegion region) {
        LandPathTypeRegistry.registerDynamic(Blocks.DEAD_BUSH,
                (_, _, pos, _) -> (pos.getX() & 1) == 0 ? PathType.DAMAGING : PathType.FENCE);
        this.set(-11, 0, 11, Blocks.DEAD_BUSH);
        this.set(-10, 0, 11, Blocks.DEAD_BUSH);

        WalkNodeEvaluator evaluator = evaluator(true);
        evaluator.prepare(region, this.adult);
        CountingContext context = new CountingContext(region, this.adult);
        check(evaluator.getPathType(context, ORIGIN.getX() - 11, ORIGIN.getY(), ORIGIN.getZ() + 11) == PathType.FENCE
                        && evaluator.getPathType(context, ORIGIN.getX() - 10, ORIGIN.getY(), ORIGIN.getZ() + 11)
                        == PathType.DAMAGING, "a mod's path types were ignored");

        context.asked = 0;
        for (BlockPos pos : BlockPos.betweenClosed(at(-13, -1, 9), at(-8, 2, 13))) {
            PathType actual = evaluator.getPathType(context, pos.getX(), pos.getY(), pos.getZ());
            PathType vanilla = Fixtures.withVanillaPaths(() -> evaluator.getPathType(
                    new PathfindingContext(region, this.adult), pos.getX(), pos.getY(), pos.getZ()));
            check(actual == vanilla, () -> "PathType beside a mod's block mismatch at (" + pos.toShortString()
                    + "): vanilla=" + vanilla + " actual=" + actual);
        }
        evaluator.done();
        // Each of the two blocks, and the one over it.
        check(context.asked == 4, "a mod's two blocks sent " + context.asked + " path types to Fabric and vanilla");

        Query around = new Query("adult-around-mod", this.adult, at(-13, 0, 11), targets(at(-8, 0, 11)), 48, 0, 768);
        this.adult.setPos(Vec3.atBottomCenterOf(around.start));
        assertPathsEqual(around.name, Fixtures.withVanillaPaths(() -> findPath(region, around, true)),
                findPath(region, around, true));
    }
}
