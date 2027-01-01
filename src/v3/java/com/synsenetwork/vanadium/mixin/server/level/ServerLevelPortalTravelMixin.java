package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.travel.PortalTravel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Keeps who waits for the other side of a portal from ticking, and so from leaving the portal. Applied after
 * {@link ServerLevelMixin}, and so asked before it.
 */
@Mixin(value = ServerLevel.class, priority = 1100)
public abstract class ServerLevelPortalTravelMixin {
    @WrapMethod(method = "tickNonPassenger")
    private void vanadium$holdTraveller(Entity entity, Operation<Void> original) {
        if (entity.portalProcess != null) {
            PortalTravel travel = PortalTravel.of((ServerLevel) (Object) this);
            if (travel != null && travel.hold(entity)) {
                return;
            }
        }
        original.call(entity);
    }
}
