package com.synsenetwork.vanadium.mixin.world.level.pathfinder;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.navigation.PathTypeTable;
import com.synsenetwork.vanadium.navigation.PathfindingFastPath;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The paths of mobs that walk are vanilla's, but a search finds out faster what the blocks are to the mob:
 * <ul>
 * <li>A block's own path type, and how high its floor is, come from {@link PathfindingFastPath}.
 * <li>That of all blocks which the mob would take up needs no set, and the first of them is looked at once instead of
 *     twice.
 * <li>What the search asks for again comes from the table of its thread ({@link PathTypeTable}).
 * </ul>
 * {@code prepare} decides for the whole search: with {@code fastPaths} off, and for an evaluator with a
 * {@code getPathTypeWithinMobBB} of its own, all of it is vanilla's.
 *
 * <p>The wrap handlers stay small and the long body sits in its own method: a handler the JIT inlines into its wrapper
 * leaves the wrapper's {@code Operation} unallocated, a long handler would not be inlined.
 */
@Mixin(WalkNodeEvaluator.class)
public abstract class WalkNodeEvaluatorMixin extends NodeEvaluator {
    @Unique
    private static final PathType[] VANADIUM$PATH_TYPES = PathType.values();

    /** Bits of a set of path types, as are the next: bit {@code n} stands for {@code VANADIUM$PATH_TYPES[n]}. */
    @Unique
    private static final long VANADIUM$FENCE = 1L << PathType.FENCE.ordinal();

    @Unique
    private static final long VANADIUM$UNPASSABLE_RAIL = 1L << PathType.UNPASSABLE_RAIL.ordinal();

    /** Whether an evaluator's class leaves {@code getPathTypeWithinMobBB} as it is. */
    @Unique
    private static final ClassValue<Boolean> VANADIUM$IS_COVERED = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getPathTypeWithinMobBB", PathfindingContext.class, int.class, int.class,
                        int.class).getDeclaringClass() == WalkNodeEvaluator.class;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(type + " is no WalkNodeEvaluator", e);
            }
        }
    };

    /** Null unless this is a fast search. */
    @Unique
    private @Nullable PathTypeTable vanadium$types;

    /** This search's number in the table. */
    @Unique
    private long vanadium$search;

    @Shadow
    protected abstract boolean isAmphibious();

    @Inject(method = "prepare", at = @At("TAIL"))
    private void vanadium$prepare(PathNavigationRegion level, Mob entity, CallbackInfo ci) {
        if (!Vanadium.config().fastPaths || !VANADIUM$IS_COVERED.get(this.getClass())) {
            this.vanadium$types = null;
            return;
        }

        this.vanadium$types = PathTypeTable.ofThread();
        this.vanadium$search = this.vanadium$types.beginSearch();
    }

    @WrapMethod(method = "getCachedPathType")
    private PathType vanadium$getCachedPathType(int x, int y, int z, Operation<PathType> original) {
        PathTypeTable types = this.vanadium$types;
        if (types == null) {
            return original.call(x, y, z);
        }

        PathType type = types.get(this.vanadium$search, x, y, z);
        if (type == null) {
            type = this.getPathTypeOfMob(this.currentContext, x, y, z, this.mob);
            types.put(this.vanadium$search, x, y, z, type);
        }
        return type;
    }

    @WrapMethod(method = "getPathTypeOfMob")
    private PathType vanadium$getPathTypeOfMob(PathfindingContext context, int x, int y, int z, Mob mob,
                                               Operation<PathType> original) {
        if (this.vanadium$types == null) {
            return original.call(context, x, y, z, mob);
        }
        return this.vanadium$pathTypeOfMob(context, x, y, z, mob);
    }

    /** Vanilla's decision without its {@code EnumSet}. */
    @Unique
    private PathType vanadium$pathTypeOfMob(PathfindingContext context, int x, int y, int z, Mob mob) {
        PathType origin = this.getPathType(context, x, y, z);
        long types = 1L << this.vanadium$typeForMob(context, origin).ordinal();
        for (int dx = 0; dx < this.entityWidth; dx++) {
            for (int dy = 0; dy < this.entityHeight; dy++) {
                for (int dz = 0; dz < this.entityDepth; dz++) {
                    if ((dx | dy | dz) != 0) {
                        PathType type = this.getPathType(context, x + dx, y + dy, z + dz);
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
        float highestMalus = mob.getPathfindingMalus(PathType.BLOCKED);
        for (long left = types; left != 0; left &= left - 1) {
            PathType type = VANADIUM$PATH_TYPES[Long.numberOfTrailingZeros(left)];
            float malus = mob.getPathfindingMalus(type);
            if (malus < 0.0F) {
                return type;
            }
            if (malus >= highestMalus) {
                highest = type;
                highestMalus = malus;
            }
        }

        if (this.entityWidth > 1) {
            boolean closeToDanger = mob.getPathfindingMalus(origin) < highestMalus
                    && mob.getPathfindingMalus(PathType.BIG_MOBS_CLOSE_TO_DANGER) < highestMalus;
            return closeToDanger ? PathType.BIG_MOBS_CLOSE_TO_DANGER : highest;
        }
        return origin == PathType.OPEN && highestMalus == 0.0F ? PathType.OPEN : highest;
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
            if (this.getPathType(context, pos.getX(), pos.getY(), pos.getZ()) != PathType.RAIL
                    && this.getPathType(context, pos.getX(), pos.getY() - 1, pos.getZ()) != PathType.RAIL) {
                return PathType.UNPASSABLE_RAIL;
            }
        }
        return blockType;
    }

    @WrapMethod(method = "getPathType")
    private PathType vanadium$getPathType(PathfindingContext context, int x, int y, int z,
                                          Operation<PathType> original) {
        if (this.vanadium$types == null) {
            return original.call(context, x, y, z);
        }
        return PathfindingFastPath.getPathTypeStatic(context, x, y, z);
    }

    @WrapMethod(method = "getFloorLevel(Lnet/minecraft/core/BlockPos;)D")
    private double vanadium$getFloorLevel(BlockPos pos, Operation<Double> original) {
        if (this.vanadium$types == null) {
            return original.call(pos);
        }
        return PathfindingFastPath.floorLevel(this.currentContext.level(), pos, this.canFloat() || this.isAmphibious());
    }
}
