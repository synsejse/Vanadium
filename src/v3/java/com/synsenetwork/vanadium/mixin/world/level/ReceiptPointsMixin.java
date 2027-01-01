package com.synsenetwork.vanadium.mixin.world.level;

import com.synsenetwork.vanadium.action.ReadyActions;
import com.synsenetwork.vanadium.action.ReadyActionsAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

/**
 * Lets {@link ReadyActions} run between the ticks of two entities, so that no player waits for all of them. An entity's
 * own tick may break blocks, too, and the level checks each entity anew before its tick.
 *
 * <p>Behind this method rather than {@code ServerLevel.tickNonPassenger}, which is skipped for what has turns.
 */
@Mixin(Level.class)
public abstract class ReceiptPointsMixin {
    @Inject(method = "guardEntityTick", at = @At("RETURN"))
    private void vanadium$runReadyActions(Consumer<?> tick, Entity entity, CallbackInfo ci) {
        if ((Object) this instanceof ServerLevel level) {
            ((ReadyActionsAccess) level.getServer()).vanadium$readyActions().runNext();
        }
    }
}
