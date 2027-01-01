package com.synsenetwork.vanadium.mixin.world.level.pathfinder;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Classifies registered states on the server thread before a villager needs a path. */
@Mixin(WalkNodeEvaluator.class)
public interface WalkNodeEvaluatorInvoker {
    @Invoker("getPathTypeFromState")
    static PathType vanadium$pathType(BlockGetter level, BlockPos pos) {
        throw new AssertionError();
    }
}
