package com.synsenetwork.vanadium.mixin.world.entity.ai.behavior;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.VillagerGoalPackages;
import org.spongepowered.asm.mixin.Mixin;

/**
 * {@code AcquirePoi} validates candidate bed POIs through {@code validateBedPoi}, which calls
 * {@code level.getBlockState(pos)} without checking whether the bed's chunk is loaded. A villager near the
 * simulation border can therefore force a synchronous FULL chunk load on the server thread mid-wave.
 * Skip unloaded chunks instead: pathfinding treats unloaded chunks as air anyway.
 */
@Mixin(VillagerGoalPackages.class)
public abstract class VillagerGoalPackagesMixin {
    @WrapMethod(method = "validateBedPoi")
    private static boolean vanadium$skipUnloadedBedPoi(ServerLevel level, BlockPos pos, Operation<Boolean> original) {
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
            return false;
        }
        return original.call(level, pos);
    }
}
