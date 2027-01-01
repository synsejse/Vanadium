package com.synsenetwork.vanadium.mixin.world.level.levelgen;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.levelgen.PhantomSpawner;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A round goes over all players once every one to two minutes. It must not end at the first whose surroundings are
 * still loading.
 */
@Mixin(PhantomSpawner.class)
public abstract class PhantomSpawnerMixin {
    /** How far from a player it looks at a block. */
    @Unique
    private static final int VANADIUM$REACH = 10;

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;isSpectator()Z"))
    private boolean vanadium$passOverLoading(ServerPlayer player, Operation<Boolean> original) {
        if (original.call(player)) {
            return true;
        }

        AABB surroundings = new AABB(player.blockPosition()).inflate(VANADIUM$REACH);
        return player.level().getChunkSource() instanceof ParallelChunkCache chunks && !chunks.isLoaded(surroundings);
    }
}
