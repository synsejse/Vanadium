package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** An entity can stay loaded after leaving ticking range. Stop its turns when it leaves the tick list. */
@Mixin(targets = "net.minecraft.server.level.ServerLevel$EntityCallbacks")
public abstract class EntityCallbacksMixin {
    @Inject(method = "onTickingEnd(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"))
    private void vanadium$stopTicking(Entity entity, CallbackInfo ci) {
        if (entity.level() instanceof ServerLevel level) {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation != null) {
                simulation.mobs().remove(entity);
                simulation.vehicles().remove(entity);
                simulation.arrows().remove(entity);
                simulation.drops().remove(entity);
            }
        }
    }
}
