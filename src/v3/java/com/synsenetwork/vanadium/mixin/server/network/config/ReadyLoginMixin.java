package com.synsenetwork.vanadium.mixin.server.network.config;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.travel.LoginArea;
import com.synsenetwork.vanadium.travel.LoginAreaAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla knows the place of a login from here on, and so which chunks the login has to wait for. */
@Mixin(targets = "net.minecraft.server.network.config.PrepareSpawnTask$Ready")
public abstract class ReadyLoginMixin {
    @Unique
    private boolean vanadium$waitsInConfiguration;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$awaitArea(PrepareSpawnTask task, ServerLevel level, Vec3 position, Vec2 angle,
            CallbackInfo ci) {
        if (VanadiumServer.instance() != null) {
            ((LoginAreaAccess) task).vanadium$awaitArea(new LoginArea(level,
                    ChunkPos.containing(BlockPos.containing(position)), PrepareSpawnTask.PREPARE_CHUNK_RADIUS));
            this.vanadium$waitsInConfiguration = true;
        }
    }

    /** The configuration listener rechecks immediately before spawnPlayer, the only call here. */
    @WrapOperation(method = "spawn", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;waitForEntities("
                    + "Lnet/minecraft/world/level/ChunkPos;I)V"))
    private void vanadium$skipCheckedArea(ServerLevel level, ChunkPos center, int radius, Operation<Void> original) {
        if (!this.vanadium$waitsInConfiguration) {
            original.call(level, center, radius);
        }
    }
}
