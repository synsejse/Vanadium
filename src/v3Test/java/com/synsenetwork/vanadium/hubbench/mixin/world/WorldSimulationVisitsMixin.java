package com.synsenetwork.vanadium.hubbench.mixin.world;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.synsenetwork.vanadium.hubbench.EntityVisits;
import com.synsenetwork.vanadium.hubbench.EntityVisitsAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Only its answer tells whether v3 or Minecraft ticks an entity. It is handed on as it is. */
@Mixin(WorldSimulation.class)
public abstract class WorldSimulationVisitsMixin {
    @Shadow
    @Final
    private ServerLevel level;

    @ModifyReturnValue(method = "tick", at = @At("RETURN"))
    private boolean vanadium$noteAnswer(boolean simulated) {
        EntityVisits visits = ((EntityVisitsAccess) this.level).vanadium$entityVisits();
        if (visits != null) {
            visits.noteAnswer(simulated);
        }
        return simulated;
    }
}
