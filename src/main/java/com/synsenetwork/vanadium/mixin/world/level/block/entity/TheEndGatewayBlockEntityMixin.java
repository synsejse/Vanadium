package com.synsenetwork.vanadium.mixin.world.level.block.entity;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.ArrivalSearches;
import com.synsenetwork.vanadium.chunk.ChunkArea;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A gateway's first use walks through chunks nobody has seen to find its exit ({@link ArrivalSearches}), then builds
 * one there.
 */
@Mixin(TheEndGatewayBlockEntity.class)
public abstract class TheEndGatewayBlockEntityMixin {
    /** The island and the gateway it builds next reach at most this far from the place it has found. */
    @Unique
    private static final ChunkArea VANADIUM$EXIT = new ChunkArea(2, ChunkStatus.FULL);

    @ModifyReturnValue(method = "findExitPortalXZPosTentative", at = @At("RETURN"))
    private static Vec3 vanadium$awaitExit(Vec3 exit, ServerLevel level, BlockPos gateway) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.arrivals().require(level, new ChunkPos(Mth.floor(exit.x / 16.0), Mth.floor(exit.z / 16.0)),
                    VANADIUM$EXIT);
        }
        return exit;
    }
}
