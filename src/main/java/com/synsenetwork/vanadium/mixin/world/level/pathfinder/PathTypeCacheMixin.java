package com.synsenetwork.vanadium.mixin.world.level.pathfinder;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Vanilla caches the path types of a level's blocks for all of its mobs, in two arrays that no longer match when
 * several mobs look for their paths at the same time. With Lithium's {@code ai.pathing} each block state knows its
 * type, so that looking at the block costs no more than looking it up here: nothing is cached.
 */
@Mixin(PathTypeCache.class)
public abstract class PathTypeCacheMixin {
    /**
     * @author Vanadium
     * @reason Mobs on several threads ask at the same time.
     */
    @Overwrite
    public PathType getOrCompute(BlockGetter level, BlockPos pos) {
        return WalkNodeEvaluator.getPathTypeFromState(level, pos);
    }

    /**
     * @author Vanadium
     * @reason Nothing is cached.
     */
    @Overwrite
    public void invalidate(BlockPos pos) {
    }
}
