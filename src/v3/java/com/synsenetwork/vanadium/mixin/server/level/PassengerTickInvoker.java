package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Lets the riders of a boat that has turns of its own have vanilla's tick. Server thread. */
@Mixin(ServerLevel.class)
public interface PassengerTickInvoker {
    @Invoker("tickPassenger")
    void vanadium$tickPassenger(Entity vehicle, Entity passenger);
}
