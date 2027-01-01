package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A turn may still have clicks of a menu when vanilla closes it or takes the player away. They end before. */
@Mixin(ServerPlayer.class)
public abstract class MenuClosingMixin {
    /**
     * The first is before the client is told, which takes no corrections of this menu after that. The second is for
     * those who close it without telling.
     */
    @Inject(method = {"closeContainer", "doCloseContainer"}, at = @At("HEAD"))
    private void vanadium$closeMenu(CallbackInfo ci) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        WorldSimulation simulation = WorldSimulation.of(player.level());
        if (simulation != null) {
            simulation.menus().closeMenu(player);
        }
    }

    /** From another level the menu would be out of reach. */
    @Inject(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)"
            + "Lnet/minecraft/server/level/ServerPlayer;", at = @At("HEAD"))
    private void vanadium$settleBeforeTeleport(TeleportTransition transition,
            CallbackInfoReturnable<ServerPlayer> cir) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        WorldSimulation simulation = WorldSimulation.of(player.level());
        if (simulation != null) {
            simulation.menus().settleAll(player);
        }
    }
}
