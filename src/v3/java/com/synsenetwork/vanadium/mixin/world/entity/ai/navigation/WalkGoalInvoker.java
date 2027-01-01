package com.synsenetwork.vanadium.mixin.world.entity.ai.navigation;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Where a walk on the ground ends whose target is in the air or in a solid block. Server thread. */
@Mixin(GroundPathNavigation.class)
public interface WalkGoalInvoker {
    /** Reads one column of the chunk. */
    @Invoker("findSurfacePosition")
    BlockPos vanadium$surfaceAt(LevelChunk chunk, BlockPos pos, int reachRange);
}
