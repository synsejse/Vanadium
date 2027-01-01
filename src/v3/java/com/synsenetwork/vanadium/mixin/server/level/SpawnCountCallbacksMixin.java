package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.spawning.SpawnCounts;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps {@link SpawnCounts} in step with the entities that {@code ServerLevel.getAllEntities} has. At the head, because
 * a listener of a mod can remove an entity while it is being added.
 */
@Mixin(targets = "net.minecraft.server.level.ServerLevel$EntityCallbacks")
public abstract class SpawnCountCallbacksMixin {
    @Inject(method = "onTrackingStart(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"))
    private void vanadium$count(Entity entity, CallbackInfo ci) {
        SpawnCounts counts = entity.level() instanceof ServerLevel level ? SpawnCounts.of(level) : null;
        if (counts != null) {
            counts.add(entity);
        }
    }

    @Inject(method = "onTrackingEnd(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"))
    private void vanadium$uncount(Entity entity, CallbackInfo ci) {
        SpawnCounts counts = entity.level() instanceof ServerLevel level ? SpawnCounts.of(level) : null;
        if (counts != null) {
            counts.remove(entity);
        }
    }

    @Inject(method = "onSectionChange(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"))
    private void vanadium$moveCount(Entity entity, CallbackInfo ci) {
        SpawnCounts counts = entity.level() instanceof ServerLevel level ? SpawnCounts.of(level) : null;
        if (counts != null) {
            counts.move(entity);
        }
    }
}
