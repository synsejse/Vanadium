package com.synsenetwork.vanadium.mixin.world.level.pathfinder;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.navigation.NodePoolAccess;
import com.synsenetwork.vanadium.navigation.WalkScratch;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** The nodes of a fast search come from its thread's {@link WalkScratch}. */
@Mixin(NodeEvaluator.class)
public abstract class NodeEvaluatorMixin implements NodePoolAccess {
    @Unique
    private @Nullable WalkScratch vanadium$nodeScratch;

    @Override
    public void vanadium$beginNodePool() {
        this.vanadium$nodeScratch = WalkScratch.borrow();
    }

    @Override
    public void vanadium$endNodePool() {
        this.vanadium$nodeScratch.release();
        this.vanadium$nodeScratch = null;
    }

    @Override
    public @Nullable WalkScratch vanadium$nodeScratch() {
        return this.vanadium$nodeScratch;
    }

    /** Vanilla's map holds the nodes of every other search. */
    @WrapMethod(method = "getNode(III)Lnet/minecraft/world/level/pathfinder/Node;")
    private Node vanadium$getNode(int x, int y, int z, Operation<Node> original) {
        WalkScratch scratch = this.vanadium$nodeScratch;
        if (scratch == null) {
            return original.call(x, y, z);
        }
        return scratch.node(x, y, z);
    }
}
