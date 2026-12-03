package com.synsenetwork.vanadium.mixin.world.level.block;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.chunk.AsyncPortal;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.portal.PortalForcer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Feeds a precomputed async portal search result into {@link NetherPortalBlock#getExitPortal}. */
@Mixin(NetherPortalBlock.class)
public abstract class NetherPortalBlockMixin {
    @WrapOperation(method = "getExitPortal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/portal/PortalForcer;findClosestPortalPosition(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/level/border/WorldBorder;)Ljava/util/Optional;"))
    private Optional<BlockPos> vanadium$usePrecomputedPortal(PortalForcer forcer, BlockPos pos, boolean isNether,
            WorldBorder border, Operation<Optional<BlockPos>> original) {
        Optional<BlockPos> precomputed = AsyncPortal.consumePrecomputed();
        if (precomputed != null) return precomputed;
        return original.call(forcer, pos, isNether, border);
    }
}
