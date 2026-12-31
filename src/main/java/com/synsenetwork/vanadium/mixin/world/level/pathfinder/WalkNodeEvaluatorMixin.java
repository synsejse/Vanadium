package com.synsenetwork.vanadium.mixin.world.level.pathfinder;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.navigation.NodePoolAccess;
import com.synsenetwork.vanadium.navigation.PathfindingFastPath;
import it.unimi.dsi.fastutil.objects.Object2BooleanMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Exact per-search optimizations for {@link WalkNodeEvaluator}:
 * - Thread-local borrowed, generation-stamped spatial direct-mapped caches for per-search path types and floor levels
 *   (zero per-mob memory overhead, stays hot in each worker's L1/L2 cache, zero per-search {@code Arrays.fill}).
 * - Per-search {@code float[27]} malus snapshot (loaded lazily after {@code prepare} so subclasses like
 *   {@code AmphibiousNodeEvaluator} that adjust maluses in {@code prepare} are reflected) and cached {@code maxUpStep}.
 * - Allocation-free {@code getPathTypeOfMob} (1x1x1, 1x2x1 and ordinal bitmask paths) that reuses the already-evaluated
 *   origin cell instead of calling {@code getPathType(context, x, y, z)} a second time on every walkable cell.
 * - Subclass overrides of {@code getPathType}, {@code getPathTypeWithinMobBB} and {@code getFloorLevel} keep virtual
 *   dispatch.
 *
 * <p>Every replacement wraps vanilla's method and calls it when the fast path does not apply. {@code prepare} decides
 * for the whole search: it borrows the scratch only while {@code fastPaths} is on, and the search-state methods
 * follow {@code vanadium$scratch}. The two stateless lookups, {@code getPathType} and {@code getPathTypeOfMob}, are
 * also called outside searches and follow the option itself.
 *
 * <p>The wrap handlers stay small and the long bodies sit in their own methods: a handler the JIT inlines into its
 * wrapper leaves the wrapper's {@code Operation} unallocated, a long handler would not be inlined.
 */
@Mixin(WalkNodeEvaluator.class)
public abstract class WalkNodeEvaluatorMixin extends NodeEvaluator {
    @Unique
    private static final ClassValue<Boolean> VANADIUM$DEFAULT_MOB_BB = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getPathTypeWithinMobBB", PathfindingContext.class, int.class, int.class,
                        int.class)
                        .getDeclaringClass() == WalkNodeEvaluator.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    @Unique
    private static final ClassValue<Boolean> VANADIUM$DEFAULT_FLOOR_LEVEL = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            Class<?> current = type;
            while (current != null && current != WalkNodeEvaluator.class) {
                try {
                    current.getDeclaredMethod("getFloorLevel", BlockPos.class);
                    return false;
                } catch (NoSuchMethodException ignored) {
                    current = current.getSuperclass();
                }
            }
            return true;
        }
    };

    @Shadow
    @Final
    private Object2BooleanMap<AABB> collisionCache;

    @Shadow
    @Final
    private Node[] reusableNeighbors;

    @Shadow
    protected abstract boolean isAmphibious();

    @Shadow
    protected abstract double getFloorLevel(BlockPos pos);

    @Shadow
    protected abstract PathType getCachedPathType(int x, int y, int z);

    @Shadow
    protected abstract @Nullable Node findAcceptedNode(int x, int y, int z, int jumpSize, double nodeHeight,
            Direction travelDirection, PathType blockPathTypeCurrent);

    @Shadow
    protected abstract boolean isNeighborValid(@Nullable Node neighbor, Node current);

    @Shadow
    protected abstract boolean isDiagonalValid(Node pos, @Nullable Node ew, @Nullable Node ns);

    @Shadow
    protected abstract boolean isDiagonalValid(@Nullable Node diagonal);

    @Shadow
    private static boolean doesBlockHavePartialCollision(PathType type) {
        throw new AssertionError();
    }

    @Shadow
    private boolean canReachWithoutCollision(Node posTo) {
        throw new AssertionError();
    }

    @Shadow
    private Node getNodeAndUpdateCostToMax(int x, int y, int z, PathType pathType, float cost) {
        throw new AssertionError();
    }

    @Shadow
    private Node getClosedNode(int x, int y, int z, PathType pathType) {
        throw new AssertionError();
    }

    @Shadow
    private @Nullable Node tryJumpOn(int x, int y, int z, int jumpSize, double nodeHeight, Direction travelDirection,
                                     PathType blockPathTypeCurrent, BlockPos.MutableBlockPos reusablePos) {
        throw new AssertionError();
    }

    @Shadow
    private @Nullable Node tryFindFirstNonWaterBelow(int x, int y, int z, @Nullable Node best) {
        throw new AssertionError();
    }

    @Shadow
    private Node tryFindFirstGroundNodeBelow(int x, int y, int z) {
        throw new AssertionError();
    }

    @Unique
    private final float[] vanadium$malus = new float[PathfindingFastPath.PATH_TYPES.length];

    @Unique
    private final BlockPos.MutableBlockPos vanadium$pos = new BlockPos.MutableBlockPos();

    /** Non-null from {@code prepare} to {@code done} of a search that started with {@code fastPaths} on. */
    @Unique
    private PathfindingFastPath.@Nullable WalkScratch vanadium$scratch;

    @Unique
    private boolean vanadium$ownsScratch;

    @Unique
    private double vanadium$mobJumpHeight = 1.125;

    @Unique
    private int vanadium$jumpSize = 1;

    @Unique
    private boolean vanadium$malusLoaded;

    @Unique
    private boolean vanadium$exactWalkClass;

    @Unique
    private boolean vanadium$usesDefaultMobBB;

    @Unique
    private boolean vanadium$usesDefaultFloorLevel;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        Class<?> selfClass = this.getClass();
        this.vanadium$exactWalkClass = selfClass == WalkNodeEvaluator.class;
        this.vanadium$usesDefaultMobBB = this.vanadium$exactWalkClass || VANADIUM$DEFAULT_MOB_BB.get(selfClass);
        this.vanadium$usesDefaultFloorLevel = this.vanadium$exactWalkClass
                || VANADIUM$DEFAULT_FLOOR_LEVEL.get(selfClass);
    }

    @Inject(method = "prepare", at = @At("TAIL"))
    private void vanadium$prepare(PathNavigationRegion level, Mob entity, CallbackInfo ci) {
        if (this.vanadium$ownsScratch) {
            PathfindingFastPath.releaseWalkScratch(this.vanadium$scratch);
            this.vanadium$ownsScratch = false;
        }
        this.vanadium$scratch = null;
        if (!Vanadium.config().fastPaths) {
            return;
        }

        PathfindingFastPath.WalkScratch shared = ((NodePoolAccess) (Object) this).vanadium$nodeScratch();
        if (shared != null) {
            this.vanadium$scratch = shared;
            this.vanadium$ownsScratch = false;
        } else {
            this.vanadium$scratch = PathfindingFastPath.borrowWalkScratch();
            this.vanadium$ownsScratch = true;
        }
        float step = entity.maxUpStep();
        this.vanadium$mobJumpHeight = Math.max(1.125, step);
        this.vanadium$jumpSize = Mth.floor(Math.max(1.0F, step));
        this.vanadium$malusLoaded = false;
    }

    @Inject(method = "done", at = @At("HEAD"))
    private void vanadium$done(CallbackInfo ci) {
        if (this.vanadium$ownsScratch) {
            PathfindingFastPath.releaseWalkScratch(this.vanadium$scratch);
            this.vanadium$ownsScratch = false;
        }
        this.vanadium$scratch = null;
        this.vanadium$malusLoaded = false;
    }

    @Unique
    private float[] vanadium$malusTable(Mob mob) {
        if (!this.vanadium$malusLoaded) {
            PathType[] types = PathfindingFastPath.PATH_TYPES;
            float[] table = this.vanadium$malus;
            for (int i = 0; i < types.length; i++) {
                table[i] = mob.getPathfindingMalus(types[i]);
            }
            this.vanadium$malusLoaded = true;
        }
        return this.vanadium$malus;
    }

    @Unique
    private float vanadium$malusOf(Mob mob, PathType type) {
        return this.vanadium$scratch != null && mob == this.mob
                ? this.vanadium$malusTable(mob)[type.ordinal()]
                : mob.getPathfindingMalus(type);
    }

    /**
     * Avoids iterator and {@code BlockPos} allocations and reuses the cached {@code maxUpStep}, maluses and floor
     * level.
     */
    @WrapMethod(method = "getNeighbors")
    private int vanadium$getNeighbors(Node[] neighbors, Node pos, Operation<Integer> original) {
        if (this.vanadium$scratch == null) {
            return original.call(neighbors, pos);
        }
        return this.vanadium$neighbors(neighbors, pos);
    }

    @Unique
    private int vanadium$neighbors(Node[] neighbors, Node pos) {
        int p = 0;
        int jumpSize = 0;
        PathType blockPathTypeAbove = this.getCachedPathType(pos.x, pos.y + 1, pos.z);
        PathType blockPathTypeCurrent = this.getCachedPathType(pos.x, pos.y, pos.z);
        if (this.vanadium$malusOf(this.mob, blockPathTypeAbove) >= 0.0F
                && blockPathTypeCurrent != PathType.STICKY_HONEY) {
            jumpSize = this.vanadium$jumpSize;
        }

        double posHeight = this.vanadium$usesDefaultFloorLevel
                ? this.vanadium$floorLevel(pos.x, pos.y, pos.z)
                : this.getFloorLevel(new BlockPos(pos.x, pos.y, pos.z));

        Direction[] horizontals = PathfindingFastPath.HORIZONTAL_DIRECTIONS;
        for (int i = 0; i < 4; i++) {
            Direction direction = horizontals[i];
            Node node = this.findAcceptedNode(
                    pos.x + direction.getStepX(), pos.y, pos.z + direction.getStepZ(),
                    jumpSize, posHeight, direction, blockPathTypeCurrent);
            this.reusableNeighbors[direction.get2DDataValue()] = node;
            if (this.isNeighborValid(node, pos)) {
                neighbors[p++] = node;
            }
        }

        for (int i = 0; i < 4; i++) {
            Direction direction = horizontals[i];
            Direction secondDirection = direction.getClockWise();
            if (this.isDiagonalValid(pos, this.reusableNeighbors[direction.get2DDataValue()],
                    this.reusableNeighbors[secondDirection.get2DDataValue()])) {
                Node diagonalNode = this.findAcceptedNode(
                        pos.x + direction.getStepX() + secondDirection.getStepX(),
                        pos.y,
                        pos.z + direction.getStepZ() + secondDirection.getStepZ(),
                        jumpSize,
                        posHeight,
                        direction,
                        blockPathTypeCurrent);
                if (this.isDiagonalValid(diagonalNode)) {
                    neighbors[p++] = diagonalNode;
                }
            }
        }

        return p;
    }

    /** Reuses the per-search floor-level cache and avoids the {@code BlockPos.below()} allocation. */
    @WrapMethod(method = "getFloorLevel(Lnet/minecraft/core/BlockPos;)D")
    private double vanadium$getFloorLevel(BlockPos pos, Operation<Double> original) {
        if (this.vanadium$scratch == null) {
            return original.call(pos);
        }
        return this.vanadium$floorLevel(pos.getX(), pos.getY(), pos.getZ());
    }

    /** Only during a fast search: reads {@code vanadium$scratch}. */
    @Unique
    private double vanadium$floorLevel(int x, int y, int z) {
        PathfindingFastPath.WalkScratch scratch = this.vanadium$scratch;
        int idx = (((x & 31) | ((z & 31) << 5)) ^ ((y & 7) << 7)) & PathfindingFastPath.WalkScratch.FLOOR_CACHE_MASK;
        long key = BlockPos.asLong(x, y, z);
        int gen = scratch.gen;
        if (scratch.floorGen[idx] == gen && scratch.floorKey[idx] == key) {
            return scratch.floorVal[idx];
        }

        double computed = PathfindingFastPath.computeFloorLevel(
                this.currentContext.level(), x, y, z, this.canFloat() || this.isAmphibious(), this.vanadium$pos);
        scratch.floorGen[idx] = gen;
        scratch.floorKey[idx] = key;
        scratch.floorVal[idx] = computed;
        return computed;
    }

    /**
     * Avoids the per-call {@code MutableBlockPos} allocation and uses the cached floor level, jump height and malus
     * table.
     */
    @WrapMethod(method = "findAcceptedNode")
    private @Nullable Node vanadium$findAcceptedNode(
            int x,
            int y,
            int z,
            int jumpSize,
            double nodeHeight,
            Direction travelDirection,
            PathType blockPathTypeCurrent,
            Operation<Node> original) {
        if (this.vanadium$scratch == null) {
            return original.call(x, y, z, jumpSize, nodeHeight, travelDirection, blockPathTypeCurrent);
        }
        return this.vanadium$acceptedNode(x, y, z, jumpSize, nodeHeight, travelDirection, blockPathTypeCurrent);
    }

    @Unique
    private @Nullable Node vanadium$acceptedNode(
            int x, int y, int z, int jumpSize, double nodeHeight, Direction travelDirection,
            PathType blockPathTypeCurrent) {
        Node best = null;
        double maxYTarget = this.vanadium$usesDefaultFloorLevel
                ? this.vanadium$floorLevel(x, y, z)
                : this.getFloorLevel(this.vanadium$pos.set(x, y, z));
        if (maxYTarget - nodeHeight > this.vanadium$mobJumpHeight) {
            return null;
        }

        PathType pathType = this.getCachedPathType(x, y, z);
        float pathCost = this.vanadium$malusOf(this.mob, pathType);
        if (pathCost >= 0.0F) {
            best = this.getNodeAndUpdateCostToMax(x, y, z, pathType, pathCost);
        }

        if (doesBlockHavePartialCollision(blockPathTypeCurrent) && best != null && best.costMalus >= 0.0F
                && !this.canReachWithoutCollision(best)) {
            best = null;
        }

        if (pathType != PathType.WALKABLE && (!this.isAmphibious() || pathType != PathType.WATER)) {
            if ((best == null || best.costMalus < 0.0F)
                    && jumpSize > 0
                    && (pathType != PathType.FENCE || this.canWalkOverFences())
                    && pathType != PathType.UNPASSABLE_RAIL
                    && pathType != PathType.TRAPDOOR
                    && pathType != PathType.POWDER_SNOW) {
                best = this.tryJumpOn(x, y, z, jumpSize, nodeHeight, travelDirection, blockPathTypeCurrent,
                        this.vanadium$pos);
            } else if (!this.isAmphibious() && pathType == PathType.WATER && !this.canFloat()) {
                best = this.tryFindFirstNonWaterBelow(x, y, z, best);
            } else if (pathType == PathType.OPEN) {
                best = this.tryFindFirstGroundNodeBelow(x, y, z);
            } else if (doesBlockHavePartialCollision(pathType) && best == null) {
                best = this.getClosedNode(x, y, z, pathType);
            }

            return best;
        } else {
            return best;
        }
    }

    /** Avoids the capturing lambda of vanilla's {@code computeIfAbsent}. */
    @WrapMethod(method = "hasCollisions")
    private boolean vanadium$hasCollisions(AABB aabb, Operation<Boolean> original) {
        if (this.vanadium$scratch == null) {
            return original.call(aabb);
        }
        if (this.collisionCache.containsKey(aabb)) {
            return this.collisionCache.getBoolean(aabb);
        }

        boolean collided = !this.currentContext.level().noCollision(this.mob, aabb);
        this.collisionCache.put(aabb, collided);
        return collided;
    }

    /** A thread-local generation-stamped spatial cache instead of {@code Long2ObjectOpenHashMap.computeIfAbsent}. */
    @WrapMethod(method = "getCachedPathType")
    private PathType vanadium$getCachedPathType(int x, int y, int z, Operation<PathType> original) {
        PathfindingFastPath.WalkScratch scratch = this.vanadium$scratch;
        if (scratch == null) {
            return original.call(x, y, z);
        }

        int idx = (((x & 31) | ((z & 31) << 5)
                | ((y & 1) << 10)) ^ (((y >> 1) & 7) << 7)) & PathfindingFastPath.WalkScratch.TYPE_CACHE_MASK;
        long key = BlockPos.asLong(x, y, z);
        int gen = scratch.gen;
        if (scratch.typeGen[idx] == gen && scratch.typeKey[idx] == key) {
            PathType hit = scratch.typeVal[idx];
            if (hit != null) {
                return hit;
            }
        }
        PathType computed = this.getPathTypeOfMob(this.currentContext, x, y, z, this.mob);
        scratch.typeGen[idx] = gen;
        scratch.typeKey[idx] = key;
        scratch.typeVal[idx] = computed;
        return computed;
    }

    /**
     * Eliminates the {@code EnumSet} allocation and the redundant second {@code getPathType(context, x, y, z)}
     * evaluation on every multi-type cell while preserving exact vanilla precedence, ordinal tie-breaking and subclass
     * dispatch. Vanilla's method serves a subclass that overrides {@code getPathTypeWithinMobBB} and an evaluator
     * without a size.
     */
    @WrapMethod(method = "getPathTypeOfMob")
    private PathType vanadium$getPathTypeOfMob(
            PathfindingContext context, int x, int y, int z, Mob mob, Operation<PathType> original) {
        if (!Vanadium.config().fastPaths
                || !this.vanadium$usesDefaultMobBB
                || this.entityWidth <= 0
                || this.entityHeight <= 0
                || this.entityDepth <= 0) {
            return original.call(context, x, y, z, mob);
        }
        return this.vanadium$pathTypeOfMob(context, x, y, z, mob);
    }

    @Unique
    private PathType vanadium$pathTypeOfMob(PathfindingContext context, int x, int y, int z, Mob mob) {
        boolean canPassDoors = this.canPassDoors();
        boolean canOpenDoors = this.canOpenDoors();

        // Fast path for 1x2x1 mobs (adult villagers, zombies, skeletons, creepers, etc.).
        if (this.entityWidth == 1 && this.entityHeight == 2 && this.entityDepth == 1) {
            PathType raw0 = this.vanadium$evalCellPathType(context, x, y, z);
            PathType t0 = this.vanadium$adjustCellType(context, raw0, canPassDoors, canOpenDoors);
            PathType raw1 = this.vanadium$evalCellPathType(context, x, y + 1, z);
            PathType t1 = this.vanadium$adjustCellType(context, raw1, canPassDoors, canOpenDoors);
            if (t0 == t1) {
                return t0;
            }
            if (t0 == PathType.FENCE || t1 == PathType.FENCE) {
                return PathType.FENCE;
            }
            if (t0 == PathType.UNPASSABLE_RAIL || t1 == PathType.UNPASSABLE_RAIL) {
                return PathType.UNPASSABLE_RAIL;
            }

            PathType first;
            PathType second;
            if (t0.ordinal() < t1.ordinal()) {
                first = t0;
                second = t1;
            } else {
                first = t1;
                second = t0;
            }
            PathType highestType = PathType.BLOCKED;
            float highestMalus = this.vanadium$malusOf(mob, PathType.BLOCKED);

            float m1 = this.vanadium$malusOf(mob, first);
            if (m1 < 0.0F) {
                return first;
            }
            if (m1 >= highestMalus) {
                highestMalus = m1;
                highestType = first;
            }

            float m2 = this.vanadium$malusOf(mob, second);
            if (m2 < 0.0F) {
                return second;
            }
            if (m2 >= highestMalus) {
                highestMalus = m2;
                highestType = second;
            }

            return raw0 == PathType.OPEN && highestType != PathType.OPEN && highestMalus == 0.0F
                    ? PathType.OPEN
                    : highestType;
        }

        // Fast path for 1x1x1 mobs (baby villagers, chickens, rabbits, etc.).
        if (this.entityWidth == 1 && this.entityHeight == 1 && this.entityDepth == 1) {
            PathType raw0 = this.vanadium$evalCellPathType(context, x, y, z);
            return this.vanadium$adjustCellType(context, raw0, canPassDoors, canOpenDoors);
        }

        // General footprint path using an ordinal bitmask (identical iteration order to EnumSet<PathType>).
        long mask = 0L;
        PathType rawOrigin = null;
        int w = this.entityWidth;
        int h = this.entityHeight;
        int d = this.entityDepth;
        for (int dx = 0; dx < w; dx++) {
            int xx = x + dx;
            for (int dy = 0; dy < h; dy++) {
                int yy = y + dy;
                for (int dz = 0; dz < d; dz++) {
                    PathType raw = this.vanadium$evalCellPathType(context, xx, yy, z + dz);
                    if (dx == 0 && dy == 0 && dz == 0) {
                        rawOrigin = raw;
                    }
                    PathType adjusted = this.vanadium$adjustCellType(context, raw, canPassDoors, canOpenDoors);
                    mask |= 1L << adjusted.ordinal();
                }
            }
        }

        PathType[] types = PathfindingFastPath.PATH_TYPES;
        if ((mask & (mask - 1L)) == 0L) {
            return types[Long.numberOfTrailingZeros(mask)];
        }
        if ((mask & PathfindingFastPath.FENCE_BIT) != 0L) {
            return PathType.FENCE;
        }
        if ((mask & PathfindingFastPath.UNPASSABLE_RAIL_BIT) != 0L) {
            return PathType.UNPASSABLE_RAIL;
        }

        PathType highestType = PathType.BLOCKED;
        float highestMalus = this.vanadium$malusOf(mob, PathType.BLOCKED);
        long remaining = mask;
        while (remaining != 0L) {
            int ord = Long.numberOfTrailingZeros(remaining);
            remaining &= remaining - 1L;
            PathType pathType = types[ord];
            float malus = this.vanadium$malusOf(mob, pathType);
            if (malus < 0.0F) {
                return pathType;
            }
            if (malus >= highestMalus) {
                highestMalus = malus;
                highestType = pathType;
            }
        }

        if (this.entityWidth > 1) {
            boolean isCurrentNodeCheaper = this.vanadium$malusOf(mob, rawOrigin) < highestMalus;
            boolean capMalusDueToCheapNode = isCurrentNodeCheaper
                    && this.vanadium$malusOf(mob, PathType.BIG_MOBS_CLOSE_TO_DANGER) < highestMalus;
            return capMalusDueToCheapNode ? PathType.BIG_MOBS_CLOSE_TO_DANGER : highestType;
        } else {
            return rawOrigin == PathType.OPEN && highestType != PathType.OPEN && highestMalus == 0.0F
                    ? PathType.OPEN
                    : highestType;
        }
    }

    @Unique
    private PathType vanadium$evalCellPathType(PathfindingContext context, int x, int y, int z) {
        return this.vanadium$exactWalkClass
                ? PathfindingFastPath.getPathTypeStatic(context, x, y, z)
                : this.getPathType(context, x, y, z);
    }

    @Unique
    private PathType vanadium$adjustCellType(PathfindingContext context, PathType blockType, boolean canPassDoors,
                                             boolean canOpenDoors) {
        if (blockType == PathType.DOOR_WOOD_CLOSED && canOpenDoors && canPassDoors) {
            return PathType.WALKABLE_DOOR;
        }
        if (blockType == PathType.DOOR_OPEN && !canPassDoors) {
            return PathType.BLOCKED;
        }
        if (blockType == PathType.RAIL) {
            BlockPos mobPosition = this.mob.blockPosition();
            int x = mobPosition.getX();
            int y = mobPosition.getY();
            int z = mobPosition.getZ();
            if (this.vanadium$evalCellPathType(context, x, y, z) != PathType.RAIL
                    && this.vanadium$evalCellPathType(context, x, y - 1, z) != PathType.RAIL) {
                return PathType.UNPASSABLE_RAIL;
            }
        }
        return blockType;
    }

    /** Avoids the per-call {@code MutableBlockPos} allocation and uses cross-section safe neighbor checks. */
    @WrapMethod(method = "getPathType")
    private PathType vanadium$getPathType(PathfindingContext context, int x, int y, int z,
                                          Operation<PathType> original) {
        if (!Vanadium.config().fastPaths) {
            return original.call(context, x, y, z);
        }
        return PathfindingFastPath.getPathTypeStatic(context, x, y, z);
    }
}
