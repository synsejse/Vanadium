package com.synsenetwork.vanadium.mixin.world.level.pathfinder;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Set;

/**
 * A finder does one search at a time: a villager uses its neighbour's ({@code YieldJobSiteMixin}).
 *
 * <p>Vanilla doesn't end a search that throws, but here the mob may live on ({@code skipFailedEntityTicks}), and some
 * evaluators change its maluses until then.
 */
@Mixin(PathFinder.class)
public abstract class PathFinderMixin {
    @Shadow
    @Final
    private NodeEvaluator nodeEvaluator;

    @WrapMethod(method = "findPath(Lnet/minecraft/world/level/PathNavigationRegion;Lnet/minecraft/world/entity/Mob;"
            + "Ljava/util/Set;FIF)Lnet/minecraft/world/level/pathfinder/Path;")
    private synchronized @Nullable Path vanadium$findPath(
            PathNavigationRegion level,
            Mob entity,
            Set<BlockPos> targets,
            float maxPathLength,
            int reachRange,
            float maxVisitedNodesMultiplier,
            Operation<Path> original) {
        try {
            return original.call(level, entity, targets, maxPathLength, reachRange, maxVisitedNodesMultiplier);
        } finally {
            if (this.nodeEvaluator.mob != null) {
                this.nodeEvaluator.done();
            }
        }
    }
}
