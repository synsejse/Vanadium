package com.synsenetwork.vanadium.mixin.world.level.pathfinder;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.navigation.NodePoolAccess;
import com.synsenetwork.vanadium.navigation.PathfindingFastPath;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Nodes of a fast search come from a pool ({@link PathfindingFastPath}). */
@Mixin(NodeEvaluator.class)
public abstract class NodeEvaluatorMixin implements NodePoolAccess {
    @Unique
    private PathfindingFastPath.@Nullable WalkScratch vanadium$nodeScratch;

    @Override
    public void vanadium$beginNodePool() {
        if (this.vanadium$nodeScratch != null) {
            PathfindingFastPath.releaseWalkScratch(this.vanadium$nodeScratch);
        }
        this.vanadium$nodeScratch = PathfindingFastPath.borrowWalkScratch();
    }

    @Override
    public void vanadium$endNodePool() {
        PathfindingFastPath.releaseWalkScratch(this.vanadium$nodeScratch);
        this.vanadium$nodeScratch = null;
    }

    @Override
    public PathfindingFastPath.@Nullable WalkScratch vanadium$nodeScratch() {
        return this.vanadium$nodeScratch;
    }

    /**
     * Nodes come from the per-thread generation-stamped table and pool while {@code PathFinder.findPath} has one open
     * (its fast search), and from vanilla's map otherwise.
     */
    @WrapMethod(method = "getNode(III)Lnet/minecraft/world/level/pathfinder/Node;")
    private Node vanadium$getNode(int x, int y, int z, Operation<Node> original) {
        PathfindingFastPath.WalkScratch scratch = this.vanadium$nodeScratch;
        if (scratch == null) {
            return original.call(x, y, z);
        }
        return scratch.getOrCreateNode(x, y, z);
    }
}
