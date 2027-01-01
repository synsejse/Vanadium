package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ServerExplosion;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/** Vanilla follows the rays on the server thread. Here a turn may have done that already. */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {
    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    @Final
    private @Nullable Entity source;

    @WrapMethod(method = "calculateExplodedPositions")
    private List<BlockPos> vanadium$takeTargets(Operation<List<BlockPos>> original) {
        WorldSimulation world = WorldSimulation.of(this.level);
        List<BlockPos> targets = world == null ? null : world.blasts().takeTargets(this.source);
        return targets == null ? original.call() : targets;
    }
}
