package com.synsenetwork.vanadium.mixin.server;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Rebuilds the copies of block tags used by fluids, items, orbs and falling blocks after {@code /reload}. */
@Mixin(ReloadableServerResources.class)
public abstract class ReloadedMaterialsMixin {
    /** On the server thread. Vanilla also gets here before there is a server. */
    @Inject(method = "updateComponentsAndStaticRegistryTags", at = @At("TAIL"))
    private void vanadium$reloadMaterials(CallbackInfo ci) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            return;
        }

        for (ServerLevel level : vanadium.server().getAllLevels()) {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation != null) {
                simulation.fluids().reloadMaterials();
                simulation.drops().reloadMaterials();
                simulation.orbs().reloadMaterials();
                simulation.falls().reloadMaterials();
            }
        }
    }
}
