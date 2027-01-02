package com.synsenetwork.vanadium.integration.mixin.travel;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.integration.HeldLoginEntities;
import com.synsenetwork.vanadium.save.EntitySavesAccess;
import com.synsenetwork.vanadium.travel.LoginArea;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A chunk whose entities can't be read stays that way until the server stops, and its saves fail. So
 * {@code LoginEntityChecks} only tells the login that it is one. Nothing changes while it holds none.
 */
@Mixin(LoginArea.class)
public abstract class UnreadableLoginEntitiesMixin {
    @Shadow
    @Final
    private ServerLevel level;

    @WrapOperation(method = "state", at = @At(value = "INVOKE",
            target = "Lcom/synsenetwork/vanadium/save/EntitySavesAccess;vanadium$isUnreadable(J)Z"))
    private boolean vanadium$failHeld(EntitySavesAccess entities, long chunk, Operation<Boolean> original) {
        return original.call(entities, chunk) || HeldLoginEntities.failsRead(this.level, chunk);
    }
}
