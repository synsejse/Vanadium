package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.world.WorldSimulation;
import com.synsenetwork.vanadium.world.WorldSimulationAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** Holds the level's {@link WorldSimulation}, and lets it tick its mobs in place of vanilla. */
@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin implements WorldSimulationAccess {
    @Unique
    private @Nullable WorldSimulation vanadium$simulation;

    @Override
    public @Nullable WorldSimulation vanadium$simulation() {
        return this.vanadium$simulation;
    }

    @Override
    public void vanadium$setSimulation(@Nullable WorldSimulation simulation) {
        this.vanadium$simulation = simulation;
    }

    /**
     * Copies the requested terrain and settles pickups. After the level's blocks tick and before its entities do, and
     * also while the game is frozen or the level has no players: blocks can change and chunks can come then, too.
     */
    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;hasActiveTickets()Z"))
    private void vanadium$pump(BooleanSupplier haveTime, CallbackInfo ci) {
        WorldSimulation simulation = this.vanadium$simulation;
        if (simulation != null) {
            simulation.columns().pump();
            simulation.pickups().pump();
            simulation.merges().pump();
            simulation.combat().settle();
            simulation.menus().settle();
            simulation.streaming().pump();
        }
    }

    /** A mob that has turns of its own must not be ticked by vanilla as well. */
    @WrapMethod(method = "tickNonPassenger")
    private void vanadium$tickEntity(Entity entity, Operation<Void> original) {
        WorldSimulation simulation = this.vanadium$simulation;
        if (simulation == null || !simulation.tick(entity)) {
            original.call(entity);
        }
    }

    /** A rider skips tickNonPassenger altogether and loses its independent turns before its first ride tick. */
    @Inject(method = "tickPassenger", at = @At("HEAD"))
    private void vanadium$tickPassenger(Entity vehicle, Entity passenger, CallbackInfo ci) {
        WorldSimulation simulation = this.vanadium$simulation;
        if (simulation != null) {
            simulation.mobs().remove(passenger);
            simulation.arrows().remove(passenger);
            simulation.drops().remove(passenger);
        }
    }
}
