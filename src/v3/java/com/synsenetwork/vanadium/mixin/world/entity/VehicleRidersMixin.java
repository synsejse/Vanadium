package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.vehicle.BoatAccess;
import com.synsenetwork.vanadium.vehicle.VehicleTurns;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The turns of a boat have one list of riders. They end before vanilla changes it, wherever that comes from. */
@Mixin(Entity.class)
public abstract class VehicleRidersMixin {
    /** The passenger can be a boat with riders of its own, which something else carries from here on. */
    @Inject(method = "addPassenger", at = @At("HEAD"))
    private void vanadium$beforeMount(Entity passenger, CallbackInfo ci) {
        vanadium$endTurns((Entity) (Object) this);
        vanadium$endTurns(passenger);
    }

    @Inject(method = "removePassenger", at = @At("HEAD"))
    private void vanadium$beforeDismount(Entity passenger, CallbackInfo ci) {
        vanadium$endTurns((Entity) (Object) this);
    }

    @Unique
    private static void vanadium$endTurns(Entity entity) {
        if (entity instanceof AbstractBoat boat) {
            VehicleTurns turns = ((BoatAccess) boat).vanadium$turns();
            if (turns != null) {
                turns.ridersChange(boat);
            }
        }
    }
}
