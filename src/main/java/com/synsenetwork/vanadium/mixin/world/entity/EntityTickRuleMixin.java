package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.Vanadium;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Reports the event that can make an entity tree serial ({@code EntityStage.changingSerial}): a new passenger. Its
 * persistent tick task is reclassified, with its vehicles, at the next dispatch; losing a passenger is noticed there
 * without a report.
 */
@Mixin(Entity.class)
public abstract class EntityTickRuleMixin {
    @Shadow
    public abstract Level level();

    @Inject(method = "addPassenger", at = @At("RETURN"))
    private void vanadium$reclassify(CallbackInfo ci) {
        if (this.level() instanceof ServerLevel) {
            Vanadium.frame.getEntities().getTasks().reclassify((Entity) (Object) this);
        }
    }
}
