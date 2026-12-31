package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.navigation.WalkScratch;
import net.caffeinemc.mods.lithium.common.ai.pathing.PathNodeCache;
import net.fabricmc.fabric.api.registry.LandPathTypeRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Differential parity checks for Vanadium's exact pathfinding fast paths.
 *
 * <p>Builds an obstacle course straddling chunk boundaries ({@code x = 4095|4096}, negative/positive
 * {@code z = -1|0}) and a section Y seam ({@code y = 79|80}) with doors, fences, rails, slabs, stairs, trapdoors,
 * honey, water, lava, cactus, fire, gaps and sealed barriers, then compares Vanadium's fast {@code PathFinder} +
 * {@code WalkNodeEvaluator} across adult villagers (1×2×1), baby villagers (1×1×1) and iron golems (2×3×2) for reached,
 * partial, unreachable, single-target and multi-target queries against two references: the same server with
 * {@code fastPaths} off ({@link Fixtures#withVanillaPaths}: vanilla's own methods with Lithium's mixins), on the fixed
 * and on seeded random queries, and {@link VanillaOracle}, a transcription of vanilla 26.3 that reads block states
 * directly and so is independent of Lithium too, on the fixed ones. Last come path types that a mod registers with
 * Fabric.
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

    /**
     * Unmodified vanilla 26.3 {@code WalkNodeEvaluator} + {@code PathFinder} reference oracle, free of Vanadium and
     * Lithium evaluator mixins, reading directly through {@code BlockGetter.getBlockState}.
     */
    private static final class VanillaOracle {
        private VanillaOracle() {
        }

        static PathType getPathTypeStatic(BlockGetter level, int x, int y, int z) {
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            PathType type = getPathTypeFromState(level, pos.set(x, y, z));
            if (type != PathType.OPEN || y < level.getMinY() + 1) {
                return type;
            }

            return switch (getPathTypeFromState(level, pos.set(x, y - 1, z))) {
                case OPEN, WATER, LAVA, WALKABLE -> PathType.OPEN;
                case FIRE -> PathType.FIRE;
                case DAMAGING -> PathType.DAMAGING;
                case STICKY_HONEY -> PathType.STICKY_HONEY;
                case POWDER_SNOW -> PathType.ON_TOP_OF_POWDER_SNOW;
                case DAMAGE_CAUTIOUS -> PathType.DAMAGE_CAUTIOUS;
                case TRAPDOOR -> PathType.ON_TOP_OF_TRAPDOOR;
                default -> checkNeighbourBlocks(level, x, y, z, PathType.WALKABLE);
            };
        }

        private static PathType getPathTypeFromState(BlockGetter level, BlockPos pos) {
            BlockState state = level.getBlockState(pos);
            Block block = state.getBlock();
            if (state.isAir()) {
                return PathType.OPEN;
            }
            if (state.is(BlockTags.TRAPDOORS) || state.is(Blocks.LILY_PAD) || state.is(Blocks.BIG_DRIPLEAF)) {
                return PathType.TRAPDOOR;
            }
            if (state.is(Blocks.POWDER_SNOW)) {
                return PathType.POWDER_SNOW;
            }
            if (state.is(Blocks.CACTUS) || state.is(Blocks.SWEET_BERRY_BUSH)) {
                return PathType.DAMAGING;
            }
            if (state.is(Blocks.HONEY_BLOCK)) {
                return PathType.STICKY_HONEY;
            }
            if (state.is(Blocks.COCOA)) {
                return PathType.COCOA;
            }
            if (state.is(Blocks.WITHER_ROSE) || state.is(BlockTags.SPELEOTHEMS)) {
                return PathType.DAMAGE_CAUTIOUS;
            }

            FluidState fluid = state.getFluidState();
            if (fluid.is(FluidTags.LAVA)) {
                return PathType.LAVA;
            }
            if (NodeEvaluator.isBurningBlock(state)) {
                return PathType.FIRE;
            }
            if (block instanceof DoorBlock door) {
                if (state.getValue(DoorBlock.OPEN)) {
                    return PathType.DOOR_OPEN;
                }
                return door.type().canOpenByHand() ? PathType.DOOR_WOOD_CLOSED : PathType.DOOR_IRON_CLOSED;
            }
            if (block instanceof BaseRailBlock) {
                return PathType.RAIL;
            }
            if (block instanceof LeavesBlock) {
                return PathType.LEAVES;
            }
            if (state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS)
                    || block instanceof FenceGateBlock && !state.getValue(FenceGateBlock.OPEN)) {
                return PathType.FENCE;
            }
            if (!state.isPathfindable(PathComputationType.LAND)) {
                return PathType.BLOCKED;
            }
            return fluid.is(FluidTags.WATER) ? PathType.WATER : PathType.OPEN;
        }

        private static PathType checkNeighbourBlocks(BlockGetter level, int x, int y, int z, PathType defaultType) {
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dz == 0) {
                            continue;
                        }

                        PathType type = getPathTypeFromState(level, pos.set(x + dx, y + dy, z + dz));
                        if (type == PathType.DAMAGING) {
                            return PathType.DAMAGING_IN_NEIGHBOR;
                        }
                        if (type == PathType.FIRE || type == PathType.LAVA) {
                            return PathType.FIRE_IN_NEIGHBOR;
                        }
                        if (type == PathType.WATER) {
                            return PathType.WATER_BORDER;
                        }
                        if (type == PathType.DAMAGE_CAUTIOUS) {
                            return PathType.DAMAGE_CAUTIOUS;
                        }
                    }
                }
            }
            return defaultType;
        }

        private static @Nullable Path findPath(PathNavigationRegion region, Query query, boolean opensDoorsAndFloats) {
            RefEvaluator evaluator =
                    new RefEvaluator(region, query.mob, true, opensDoorsAndFloats, opensDoorsAndFloats);
            Node from = evaluator.getStart();
            Map<Target, BlockPos> targets = new HashMap<>();
            for (BlockPos pos : query.targets) {
                targets.put(new Target(evaluator.getNode(pos.getX(), pos.getY(), pos.getZ())), pos);
            }

            Set<Target> reached = search(evaluator, query, from, targets.keySet());
            if (!reached.isEmpty()) {
                return reached.stream()
                        .map(target -> reconstruct(target.getBestNode(), targets.get(target), true))
                        .min(Comparator.comparingInt(Path::getNodeCount)).orElse(null);
            }
            return targets.keySet().stream()
                    .map(target -> reconstruct(target.getBestNode(), targets.get(target), false))
                    .min(Comparator.comparingDouble(Path::getDistToTarget).thenComparingInt(Path::getNodeCount))
                    .orElse(null);
        }

        /** Looks from the first node on until it is near a target. Returns those it has reached, if any. */
        private static Set<Target> search(RefEvaluator evaluator, Query query, Node from, Set<Target> targets) {
            BinaryHeap openSet = new BinaryHeap();
            from.g = 0;
            from.h = getBestH(from, targets);
            from.f = from.h;
            openSet.insert(from);
            int count = 0;
            Set<Target> reached = new HashSet<>();
            Node[] neighbors = new Node[32];
            while (!openSet.isEmpty()) {
                if (++count >= query.budget) {
                    break;
                }

                Node current = openSet.pop();
                current.closed = true;
                for (Target target : targets) {
                    if (current.distanceManhattan(target) <= query.reachRange) {
                        target.setReached();
                        reached.add(target);
                    }
                }
                if (!reached.isEmpty()) {
                    break;
                }
                if (current.distanceTo(from) >= query.maxPathLength) {
                    continue;
                }

                int neighborCount = evaluator.getNeighbors(neighbors, current);
                for (int i = 0; i < neighborCount; i++) {
                    visit(neighbors[i], current, query.maxPathLength, targets, openSet);
                }
            }
            return reached;
        }

        /** Opens the neighbour, or reopens it if the way over the current node is shorter. */
        private static void visit(Node neighbor, Node current, float maxPathLength, Set<Target> targets,
                                  BinaryHeap openSet) {
            float distance = current.distanceTo(neighbor);
            neighbor.walkedDistance = current.walkedDistance + distance;
            float tentativeG = current.g + distance + neighbor.costMalus;
            if (neighbor.walkedDistance >= maxPathLength || neighbor.inOpenSet() && tentativeG >= neighbor.g) {
                return;
            }

            neighbor.cameFrom = current;
            neighbor.g = tentativeG;
            neighbor.h = getBestH(neighbor, targets) * 1.5F;
            if (neighbor.inOpenSet()) {
                openSet.changeCost(neighbor, neighbor.g + neighbor.h);
            } else {
                neighbor.f = neighbor.g + neighbor.h;
                openSet.insert(neighbor);
            }
        }

        private static float getBestH(Node from, Set<Target> targets) {
            float best = Float.MAX_VALUE;
            for (Target target : targets) {
                float h = from.distanceTo(target);
                target.updateBest(h, from);
                best = Math.min(h, best);
            }
            return best;
        }

        private static Path reconstruct(Node closest, BlockPos target, boolean reached) {
            List<Node> nodes = new ArrayList<>();
            for (Node node = closest; node != null; node = node.cameFrom) {
                nodes.addFirst(node);
            }
            return new Path(nodes, target, reached);
        }
    }

    /** The oracle's {@code WalkNodeEvaluator}, for one search. */
    private static final class RefEvaluator {
        private final PathNavigationRegion level;
        private final Mob mob;
        private final boolean canPassDoors;
        private final boolean canOpenDoors;
        private final boolean canFloat;
        private final int entityWidth;
        private final int entityHeight;
        private final int entityDepth;

        /** By {@link Node#createHash}. */
        private final Map<Integer, Node> nodes = new HashMap<>();

        /** By packed block position. */
        private final Map<Long, PathType> typeCache = new HashMap<>();
        private final Map<AABB, Boolean> collisionCache = new HashMap<>();

        /** The neighbours in the four directions, by {@link Direction#get2DDataValue}. */
        private final @Nullable Node[] reusable = new Node[4];

        private RefEvaluator(PathNavigationRegion level, Mob mob, boolean canPassDoors, boolean canOpenDoors,
                             boolean canFloat) {
            this.level = level;
            this.mob = mob;
            this.canPassDoors = canPassDoors;
            this.canOpenDoors = canOpenDoors;
            this.canFloat = canFloat;
            this.entityWidth = Mth.floor(mob.getBbWidth() + 1);
            this.entityHeight = Mth.floor(mob.getBbHeight() + 1);
            this.entityDepth = Mth.floor(mob.getBbWidth() + 1);
        }

        Node getNode(int x, int y, int z) {
            return this.nodes.computeIfAbsent(Node.createHash(x, y, z), _ -> new Node(x, y, z));
        }

        Node getStart() {
            BlockPos at = this.mob.blockPosition();
            BlockPos start = new BlockPos(at.getX(), Mth.floor(this.mob.getY() + 0.5), at.getZ());
            if (this.canStartAt(start)) {
                return this.getStartNode(start);
            }

            AABB box = this.mob.getBoundingBox();
            BlockPos.MutableBlockPos corner = new BlockPos.MutableBlockPos();
            if (this.canStartAt(corner.set(box.minX, start.getY(), box.minZ))
                    || this.canStartAt(corner.set(box.minX, start.getY(), box.maxZ))
                    || this.canStartAt(corner.set(box.maxX, start.getY(), box.minZ))
                    || this.canStartAt(corner.set(box.maxX, start.getY(), box.maxZ))) {
                return this.getStartNode(corner);
            }
            return this.getStartNode(start);
        }

        private Node getStartNode(BlockPos pos) {
            Node node = this.getNode(pos.getX(), pos.getY(), pos.getZ());
            node.type = this.getCachedPathType(node.x, node.y, node.z);
            node.costMalus = this.mob.getPathfindingMalus(node.type);
            return node;
        }

        private boolean canStartAt(BlockPos pos) {
            PathType type = this.getCachedPathType(pos.getX(), pos.getY(), pos.getZ());
            return type != PathType.OPEN && this.mob.getPathfindingMalus(type) >= 0;
        }

        /** Fills in where the mob can go from the node. Returns how many those are. */
        int getNeighbors(Node[] neighbors, Node pos) {
            int count = 0;
            int jumpSize = 0;
            PathType above = this.getCachedPathType(pos.x, pos.y + 1, pos.z);
            PathType current = this.getCachedPathType(pos.x, pos.y, pos.z);
            if (this.mob.getPathfindingMalus(above) >= 0 && current != PathType.STICKY_HONEY) {
                jumpSize = Mth.floor(Math.max(1, this.mob.maxUpStep()));
            }
            double height = this.getFloorLevel(new BlockPos(pos.x, pos.y, pos.z));

            for (Direction direction : Direction.Plane.HORIZONTAL) {
                Node node = this.findAcceptedNode(pos.x + direction.getStepX(), pos.y, pos.z + direction.getStepZ(),
                        jumpSize, height, direction, current);
                this.reusable[direction.get2DDataValue()] = node;
                // Exact vanilla isNeighborValid:
                if (node != null && !node.closed && (node.costMalus >= 0 || pos.costMalus < 0)) {
                    neighbors[count++] = node;
                }
            }

            for (Direction direction : Direction.Plane.HORIZONTAL) {
                Direction second = direction.getClockWise();
                if (!this.isDiagonalValid(pos, this.reusable[direction.get2DDataValue()],
                        this.reusable[second.get2DDataValue()])) {
                    continue;
                }

                Node diagonal = this.findAcceptedNode(pos.x + direction.getStepX() + second.getStepX(), pos.y,
                        pos.z + direction.getStepZ() + second.getStepZ(), jumpSize, height, direction, current);
                if (diagonal != null && !diagonal.closed && diagonal.type != PathType.WALKABLE_DOOR
                        && diagonal.costMalus >= 0) {
                    neighbors[count++] = diagonal;
                }
            }
            return count;
        }

        private boolean isDiagonalValid(Node pos, @Nullable Node ew, @Nullable Node ns) {
            if (ns == null || ew == null || ns.y > pos.y || ew.y > pos.y) {
                return false;
            }
            if (ew.type == PathType.WALKABLE_DOOR || ns.type == PathType.WALKABLE_DOOR) {
                return false;
            }
            if (this.mob.getBbWidth() > 1 && (ew.costMalus > 0 || ns.costMalus > 0)) {
                return false;
            }

            boolean isBetweenPosts = ns.type == PathType.FENCE && ew.type == PathType.FENCE
                    && this.mob.getBbWidth() < 0.5;
            return (ns.y < pos.y || ns.costMalus >= 0 || isBetweenPosts)
                    && (ew.y < pos.y || ew.costMalus >= 0 || isBetweenPosts);
        }

        private double getFloorLevel(BlockPos pos) {
            if (this.canFloat && this.level.getFluidState(pos).is(FluidTags.ENTITY_FLOATABLE)) {
                return pos.getY() + 0.5;
            }

            BlockPos below = pos.below();
            VoxelShape shape = this.level.getBlockState(below).getCollisionShape(this.level, below);
            return below.getY() + (shape.isEmpty() ? 0 : shape.max(Direction.Axis.Y));
        }

        private @Nullable Node findAcceptedNode(int x, int y, int z, int jumpSize, double nodeHeight,
                                                Direction direction, PathType currentType) {
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            if (this.getFloorLevel(pos.set(x, y, z)) - nodeHeight > Math.max(1.125, this.mob.maxUpStep())) {
                return null;
            }

            Node best = null;
            PathType type = this.getCachedPathType(x, y, z);
            float malus = this.mob.getPathfindingMalus(type);
            if (malus >= 0) {
                best = this.getNodeAndUpdate(x, y, z, type, malus);
            }
            if (hasPartialCollision(currentType) && best != null && best.costMalus >= 0
                    && !this.canReachWithoutCollision(best)) {
                best = null;
            }
            if (type == PathType.WALKABLE) {
                return best;
            }

            if ((best == null || best.costMalus < 0) && jumpSize > 0 && type != PathType.FENCE
                    && type != PathType.UNPASSABLE_RAIL && type != PathType.TRAPDOOR
                    && type != PathType.POWDER_SNOW) {
                return this.tryJumpOn(x, y, z, jumpSize, nodeHeight, direction, currentType, pos);
            }
            if (type == PathType.WATER && !this.canFloat) {
                return this.tryFindFirstNonWaterBelow(x, y, z, best);
            }
            if (type == PathType.OPEN) {
                return this.tryFall(x, y, z);
            }
            if (hasPartialCollision(type) && best == null) {
                Node closed = this.getNode(x, y, z);
                closed.closed = true;
                closed.type = type;
                closed.costMalus = type.getMalus();
                return closed;
            }
            return best;
        }

        private @Nullable Node tryJumpOn(int x, int y, int z, int jumpSize, double nodeHeight, Direction direction,
                                         PathType currentType, BlockPos.MutableBlockPos pos) {
            Node above = this.findAcceptedNode(x, y + 1, z, jumpSize - 1, nodeHeight, direction, currentType);
            if (above == null || this.mob.getBbWidth() >= 1
                    || above.type != PathType.OPEN && above.type != PathType.WALKABLE) {
                return above;
            }

            double centerX = x - direction.getStepX() + 0.5;
            double centerZ = z - direction.getStepZ() + 0.5;
            double halfWidth = this.mob.getBbWidth() / 2.0;
            double bottom = this.getFloorLevel(pos.set(centerX, y + 1, centerZ)) + 0.001;
            double top = this.mob.getBbHeight() + this.getFloorLevel(pos.set(above.x, above.y, above.z)) - 0.002;
            AABB box = new AABB(centerX - halfWidth, bottom, centerZ - halfWidth, centerX + halfWidth, top,
                    centerZ + halfWidth);
            return this.hasCollisions(box) ? null : above;
        }

        private @Nullable Node tryFindFirstNonWaterBelow(int x, int y, int z, @Nullable Node best) {
            Node lowest = best;
            for (int below = y - 1; below > this.mob.level().getMinY(); below--) {
                PathType type = this.getCachedPathType(x, below, z);
                if (type != PathType.WATER) {
                    break;
                }

                lowest = this.getNodeAndUpdate(x, below, z, type, this.mob.getPathfindingMalus(type));
            }
            return lowest;
        }

        private Node tryFall(int x, int y, int z) {
            for (int below = y - 1; below >= this.mob.level().getMinY(); below--) {
                if (y - below > this.mob.getMaxFallDistance()) {
                    return this.blocked(x, below, z);
                }

                PathType type = this.getCachedPathType(x, below, z);
                if (type == PathType.OPEN) {
                    continue;
                }

                float malus = this.mob.getPathfindingMalus(type);
                return malus >= 0 ? this.getNodeAndUpdate(x, below, z, type, malus) : this.blocked(x, below, z);
            }
            return this.blocked(x, y, z);
        }

        private Node getNodeAndUpdate(int x, int y, int z, PathType type, float malus) {
            Node node = this.getNode(x, y, z);
            node.type = type;
            node.costMalus = Math.max(node.costMalus, malus);
            return node;
        }

        private Node blocked(int x, int y, int z) {
            Node node = this.getNode(x, y, z);
            node.type = PathType.BLOCKED;
            node.costMalus = -1;
            return node;
        }

        private static boolean hasPartialCollision(PathType type) {
            return type == PathType.FENCE || type == PathType.DOOR_WOOD_CLOSED || type == PathType.DOOR_IRON_CLOSED;
        }

        private boolean canReachWithoutCollision(Node to) {
            AABB box = this.mob.getBoundingBox();
            Vec3 delta = new Vec3(to.x - this.mob.getX() + box.getXsize() / 2,
                    to.y - this.mob.getY() + box.getYsize() / 2, to.z - this.mob.getZ() + box.getZsize() / 2);
            int steps = Mth.ceil(delta.length() / box.getSize());
            delta = delta.scale(1.0F / steps);
            for (int i = 1; i <= steps; i++) {
                box = box.move(delta);
                if (this.hasCollisions(box)) {
                    return false;
                }
            }
            return true;
        }

        private boolean hasCollisions(AABB box) {
            return this.collisionCache.computeIfAbsent(box, _ -> !this.level.noCollision(this.mob, box));
        }

        private PathType getCachedPathType(int x, int y, int z) {
            return this.typeCache.computeIfAbsent(BlockPos.asLong(x, y, z), _ -> this.getPathTypeOfMob(x, y, z));
        }

        private PathType getPathTypeOfMob(int x, int y, int z) {
            Set<PathType> types = this.getPathTypeWithinMobBB(x, y, z);
            if (types.size() == 1) {
                return types.iterator().next();
            }
            if (types.contains(PathType.FENCE)) {
                return PathType.FENCE;
            }
            if (types.contains(PathType.UNPASSABLE_RAIL)) {
                return PathType.UNPASSABLE_RAIL;
            }

            PathType highestType = PathType.BLOCKED;
            float highestMalus = this.mob.getPathfindingMalus(highestType);
            for (PathType type : types) {
                float malus = this.mob.getPathfindingMalus(type);
                if (malus < 0) {
                    return type;
                }
                if (malus >= highestMalus) {
                    highestMalus = malus;
                    highestType = type;
                }
            }

            PathType origin = VanillaOracle.getPathTypeStatic(this.level, x, y, z);
            if (this.entityWidth > 1) {
                boolean isCapped = this.mob.getPathfindingMalus(origin) < highestMalus
                        && this.mob.getPathfindingMalus(PathType.BIG_MOBS_CLOSE_TO_DANGER) < highestMalus;
                return isCapped ? PathType.BIG_MOBS_CLOSE_TO_DANGER : highestType;
            }
            return origin == PathType.OPEN && highestType != PathType.OPEN && highestMalus == 0 ? PathType.OPEN
                    : highestType;
        }

        private Set<PathType> getPathTypeWithinMobBB(int x, int y, int z) {
            Set<PathType> types = EnumSet.noneOf(PathType.class);
            for (int dx = 0; dx < this.entityWidth; dx++) {
                for (int dy = 0; dy < this.entityHeight; dy++) {
                    for (int dz = 0; dz < this.entityDepth; dz++) {
                        types.add(this.getPathType(x + dx, y + dy, z + dz));
                    }
                }
            }
            return types;
        }

        /** The block's type for this mob, which may open doors and stays on the rails it stands on. */
        private PathType getPathType(int x, int y, int z) {
            PathType type = VanillaOracle.getPathTypeStatic(this.level, x, y, z);
            if (type == PathType.DOOR_WOOD_CLOSED && this.canOpenDoors && this.canPassDoors) {
                return PathType.WALKABLE_DOOR;
            }
            if (type == PathType.DOOR_OPEN && !this.canPassDoors) {
                return PathType.BLOCKED;
            }

            BlockPos at = this.mob.blockPosition();
            if (type == PathType.RAIL
                    && VanillaOracle.getPathTypeStatic(this.level, at.getX(), at.getY(), at.getZ()) != PathType.RAIL
                    && VanillaOracle.getPathTypeStatic(this.level, at.getX(), at.getY() - 1, at.getZ())
                    != PathType.RAIL) {
                return PathType.UNPASSABLE_RAIL;
            }
            return type;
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
            PathType expected = VanillaOracle.getPathTypeStatic(region, pos.getX(), pos.getY(), pos.getZ());
            PathType actual = evaluator.getPathType(context, pos.getX(), pos.getY(), pos.getZ());
            PathType vanilla = Fixtures.withVanillaPaths(() ->
                    evaluator.getPathType(context, pos.getX(), pos.getY(), pos.getZ()));
            check(actual == expected && actual == vanilla, () -> "PathType mismatch at (" + pos.toShortString()
                    + "): oracle=" + expected + " vanilla=" + vanilla + " actual=" + actual);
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
            Path oracle = VanillaOracle.findPath(region, query, opensDoorsAndFloats);
            assertPathsEqual(query.name, oracle, actual);
            assertPathsEqual(query.name + "-vanilla",
                    Fixtures.withVanillaPaths(() -> findPath(region, query, opensDoorsAndFloats)), actual);
            found.add(actual);
            expected.add(oracle);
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
