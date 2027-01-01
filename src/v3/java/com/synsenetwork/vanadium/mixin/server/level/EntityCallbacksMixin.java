package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A mob may leave ticking range and stay loaded. Stop its turns when the level drops it from the tick list. */
@Mixin(targets = "net.minecraft.server.level.ServerLevel$EntityCallbacks")
public abstract class EntityCallbacksMixin {
    @Inject(method = "onTickingEnd(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"))
    private void vanadium$stopTicking(Entity entity, CallbackInfo ci) {
        if (entity.level() instanceof ServerLevel level) {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation != null) {
                simulation.entityUnloaded(entity);
            }
        }
    }
}
