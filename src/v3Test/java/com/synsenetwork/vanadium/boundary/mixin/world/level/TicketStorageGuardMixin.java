package com.synsenetwork.vanadium.boundary.mixin.world.level;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Turns plan which chunks a player needs, and the server thread changes the tickets. */
@Mixin(TicketStorage.class)
public abstract class TicketStorageGuardMixin {
    @Inject(method = "addTicket(JLnet/minecraft/server/level/Ticket;)Z", at = @At("HEAD"))
    private void vanadium$guardAdd(CallbackInfoReturnable<Boolean> cir) {
        WorkerBoundary.keepOut("TicketStorage.addTicket");
    }

    @Inject(method = "removeTicket(JLnet/minecraft/server/level/Ticket;)Z", at = @At("HEAD"))
    private void vanadium$guardRemove(CallbackInfoReturnable<Boolean> cir) {
        WorkerBoundary.keepOut("TicketStorage.removeTicket");
    }
}
