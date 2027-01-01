package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.travel.RespawnAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;

/** Vanilla stops the server while it looks for a place around the world's spawn. A respawn has one by then. */
@Mixin(ServerPlayer.class)
public abstract class PreparedSpawnMixin {
    @Shadow
    public ServerGamePacketListenerImpl connection;

    @WrapOperation(method = "adjustSpawnLocation", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/PlayerSpawnFinder;findSpawn("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Vec3> vanadium$usePreparedPlace(ServerLevel level, BlockPos spawn,
                                                              Operation<CompletableFuture<Vec3>> original) {
        Vec3 place = this.connection == null ? null
                : ((RespawnAccess) this.connection).vanadium$respawn().worldSpawnPlace();
        return place == null ? original.call(level, spawn) : CompletableFuture.completedFuture(place);
    }
}
