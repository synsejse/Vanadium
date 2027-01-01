package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.synsenetwork.vanadium.travel.PortalTravel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A traveller held at an End portal or gateway cannot flee while {@link PortalTravel} prepares the exit. */
@Mixin(Entity.class)
public abstract class HeldTravellerDamageMixin {
    @ModifyReturnValue(method = "isInvulnerableToBase", at = @At("RETURN"))
    private boolean vanadium$protectHeld(boolean isInvulnerable, DamageSource source) {
        Entity self = (Entity) (Object) this;
        if (isInvulnerable || source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)
                || !(self.level() instanceof ServerLevel level)) {
            return isInvulnerable;
        }
        PortalTravel travel = PortalTravel.of(level);
        return travel != null && travel.isHeld(self);
    }
}
