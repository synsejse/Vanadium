package com.synsenetwork.vanadium.mixin.world.level.pathfinder;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.navigation.NodePoolAccess;
import com.synsenetwork.vanadium.navigation.PathfindingFastPath;
import com.synsenetwork.vanadium.navigation.WalkScratch;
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
 * The paths of mobs that walk are vanilla's, but a search does less for them:
 * <ul>
 * <li>Each path type and floor level that it asks for again comes from the tables of its thread ({@link WalkScratch}).
 * <li>It asks the mob for its step height and its maluses only once. The maluses wait for the first use, since
 *     subclasses such as {@code AmphibiousNodeEvaluator} set some in their {@code prepare}.
 * <li>The path type of all blocks that the mob takes up needs no set, and the first of them is looked at once instead
 *     of twice.
 * </ul>
 * What a subclass overrides is still asked of the subclass.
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
    private static final PathType[] VANADIUM$PATH_TYPES = PathType.values();

    /** The order in which vanilla looks at a node's neighbours. */
    @Unique
    private static final Direction[] VANADIUM$HORIZONTAL =
            {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

    /** Bits of a set of path types, as are the next: bit {@code n} stands for {@code VANADIUM$PATH_TYPES[n]}. */
    @Unique
    private static final long VANADIUM$FENCE = 1L << PathType.FENCE.ordinal();

    @Unique
    private static final long VANADIUM$UNPASSABLE_RAIL = 1L << PathType.UNPASSABLE_RAIL.ordinal();

    @Unique
    private static final ClassValue<Boolean> VANADIUM$DEFAULT_MOB_BB = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getPathTypeWithinMobBB", PathfindingContext.class, int.class, int.class,
                        int.class)
                        .getDeclaringClass() == WalkNodeEvaluator.class;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(type + " is no WalkNodeEvaluator", e);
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
                } catch (NoSuchMethodException _) {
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

    @Unique
    private final float[] vanadium$malus = new float[PathType.values().length];

    @Unique
    private final BlockPos.MutableBlockPos vanadium$pos = new BlockPos.MutableBlockPos();

    /** Non-null from {@code prepare} to {@code done} of a search that started with {@code fastPaths} on. */
    @Unique
    private @Nullable WalkScratch vanadium$scratch;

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
        this.vanadium$releaseScratch();
        if (!Vanadium.config().fastPaths) {
            return;
        }

        WalkScratch shared = ((NodePoolAccess) (Object) this).vanadium$nodeScratch();
        this.vanadium$ownsScratch = shared == null;
        this.vanadium$scratch = shared != null ? shared : WalkScratch.borrow();
        float step = entity.maxUpStep();
        this.vanadium$mobJumpHeight = Math.max(1.125, step);
        this.vanadium$jumpSize = Mth.floor(Math.max(1.0F, step));
        this.vanadium$malusLoaded = false;
    }

    @Inject(method = "done", at = @At("HEAD"))
    private void vanadium$done(CallbackInfo ci) {
        this.vanadium$releaseScratch();
    }

    @Unique
    private void vanadium$releaseScratch() {
        if (this.vanadium$ownsScratch) {
            this.vanadium$scratch.release();
            this.vanadium$ownsScratch = false;
        }
        this.vanadium$scratch = null;
    }

    @Unique
    private float[] vanadium$malusTable(Mob mob) {
        if (!this.vanadium$malusLoaded) {
            for (PathType type : VANADIUM$PATH_TYPES) {
                this.vanadium$malus[type.ordinal()] = mob.getPathfindingMalus(type);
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

        for (Direction direction : VANADIUM$HORIZONTAL) {
            Node node = this.findAcceptedNode(
                    pos.x + direction.getStepX(), pos.y, pos.z + direction.getStepZ(),
                    jumpSize, posHeight, direction, blockPathTypeCurrent);
            this.reusableNeighbors[direction.get2DDataValue()] = node;
            if (this.isNeighborValid(node, pos)) {
                neighbors[p++] = node;
            }
        }

        for (Direction direction : VANADIUM$HORIZONTAL) {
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
        WalkScratch scratch = this.vanadium$scratch;
        double level = scratch.floorLevel(x, y, z);
        if (Double.isNaN(level)) {
            level = PathfindingFastPath.floorLevel(this.currentContext.level(), x, y, z,
                    this.canFloat() || this.isAmphibious(), this.vanadium$pos);
            scratch.noteFloorLevel(x, y, z, level);
        }
        return level;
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

    /** A search's path types are in its thread's scratch instead of a map. */
    @WrapMethod(method = "getCachedPathType")
    private PathType vanadium$getCachedPathType(int x, int y, int z, Operation<PathType> original) {
        WalkScratch scratch = this.vanadium$scratch;
        if (scratch == null) {
            return original.call(x, y, z);
        }

        PathType type = scratch.pathType(x, y, z);
        if (type == null) {
            type = this.getPathTypeOfMob(this.currentContext, x, y, z, this.mob);
            scratch.notePathType(x, y, z, type);
        }
        return type;
    }

    /**
     * Vanilla's decision without its {@code EnumSet} and without looking at the first block twice. Vanilla's own method
     * serves a subclass that overrides {@code getPathTypeWithinMobBB} and an evaluator without a size.
     */
    @WrapMethod(method = "getPathTypeOfMob")
    private PathType vanadium$getPathTypeOfMob(PathfindingContext context, int x, int y, int z, Mob mob,
                                               Operation<PathType> original) {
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
        PathType origin = this.vanadium$blockType(context, x, y, z);
        long types = 1L << this.vanadium$typeForMob(context, origin).ordinal();
        for (int dx = 0; dx < this.entityWidth; dx++) {
            for (int dy = 0; dy < this.entityHeight; dy++) {
                for (int dz = 0; dz < this.entityDepth; dz++) {
                    if ((dx | dy | dz) != 0) {
                        PathType type = this.vanadium$blockType(context, x + dx, y + dy, z + dz);
                        types |= 1L << this.vanadium$typeForMob(context, type).ordinal();
                    }
                }
            }
        }

        if ((types & (types - 1)) == 0) {
            return VANADIUM$PATH_TYPES[Long.numberOfTrailingZeros(types)];
        }
        if ((types & VANADIUM$FENCE) != 0) {
            return PathType.FENCE;
        }
        if ((types & VANADIUM$UNPASSABLE_RAIL) != 0) {
            return PathType.UNPASSABLE_RAIL;
        }

        PathType highest = PathType.BLOCKED;
        float highestMalus = this.vanadium$malusOf(mob, PathType.BLOCKED);
        for (long left = types; left != 0; left &= left - 1) {
            PathType type = VANADIUM$PATH_TYPES[Long.numberOfTrailingZeros(left)];
            float malus = this.vanadium$malusOf(mob, type);
            if (malus < 0.0F) {
                return type;
            }
            if (malus >= highestMalus) {
                highest = type;
                highestMalus = malus;
            }
        }

        if (this.entityWidth > 1) {
            boolean closeToDanger = this.vanadium$malusOf(mob, origin) < highestMalus
                    && this.vanadium$malusOf(mob, PathType.BIG_MOBS_CLOSE_TO_DANGER) < highestMalus;
            return closeToDanger ? PathType.BIG_MOBS_CLOSE_TO_DANGER : highest;
        }
        return origin == PathType.OPEN && highestMalus == 0.0F ? PathType.OPEN : highest;
    }

    @Unique
    private PathType vanadium$blockType(PathfindingContext context, int x, int y, int z) {
        return this.vanadium$exactWalkClass
                ? PathfindingFastPath.getPathTypeStatic(context, x, y, z)
                : this.getPathType(context, x, y, z);
    }

    /** What vanilla's {@code getPathTypeWithinMobBB} makes of a block's type for this mob. */
    @Unique
    private PathType vanadium$typeForMob(PathfindingContext context, PathType blockType) {
        if (blockType == PathType.DOOR_WOOD_CLOSED && this.canOpenDoors() && this.canPassDoors()) {
            return PathType.WALKABLE_DOOR;
        }
        if (blockType == PathType.DOOR_OPEN && !this.canPassDoors()) {
            return PathType.BLOCKED;
        }
        if (blockType == PathType.RAIL) {
            BlockPos pos = this.mob.blockPosition();
            if (this.vanadium$blockType(context, pos.getX(), pos.getY(), pos.getZ()) != PathType.RAIL
                    && this.vanadium$blockType(context, pos.getX(), pos.getY() - 1, pos.getZ()) != PathType.RAIL) {
                return PathType.UNPASSABLE_RAIL;
            }
        }
        return blockType;
    }

    /** Vanilla's method without its {@code MutableBlockPos}. */
    @WrapMethod(method = "getPathType")
    private PathType vanadium$getPathType(PathfindingContext context, int x, int y, int z,
                                          Operation<PathType> original) {
        if (!Vanadium.config().fastPaths) {
            return original.call(context, x, y, z);
        }
        return PathfindingFastPath.getPathTypeStatic(context, x, y, z);
    }
}
