package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.travel.PortalTravel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.level.portal.TeleportTransition;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla loads the other side of a Nether or End portal in the tick in which an entity leaves. {@link PortalTravel}
 * prepares it before, and lets the entity stay until then.
 */
@Mixin(Entity.class)
public abstract class EntityPortalTravelMixin {
    @WrapOperation(method = "handlePortal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/PortalProcessor;processPortalTeleportation("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;Z)Z"))
    private boolean vanadium$prepareTravel(PortalProcessor process, ServerLevel level, Entity entity,
                                           boolean allowedToTeleport, Operation<Boolean> original) {
        PortalTravel travel = PortalTravel.isNether(process) ? PortalTravel.of(level) : null;
        if (travel != null) {
            travel.prepare(entity, process);
        }
        return original.call(process, level, entity, allowedToTeleport);
    }

    @WrapOperation(method = "handlePortal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/PortalProcessor;getPortalDestination("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;)"
                    + "Lnet/minecraft/world/level/portal/TeleportTransition;"))
    private @Nullable TeleportTransition vanadium$depart(PortalProcessor process, ServerLevel level, Entity entity,
                                                         Operation<TeleportTransition> original) {
        PortalTravel travel = PortalTravel.isPrepared(process) ? PortalTravel.of(level) : null;
        return travel == null ? original.call(process, level, entity) : travel.depart(entity, process);
    }
}
