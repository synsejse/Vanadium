package com.synsenetwork.vanadium.mixin.server;

import com.synsenetwork.vanadium.locate.LocateRequests;
import com.synsenetwork.vanadium.locate.LocateRequestsAccess;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Gives the server's {@link LocateRequests} a visit before each tick. Fabric's tick events would not do, as an empty
 * server that pauses has none and its console still gets answers.
 */
@Mixin(MinecraftServer.class)
public abstract class LocateVisitsMixin implements LocateRequestsAccess {
    @Unique
    private LocateRequests vanadium$locateRequests;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createLocateRequests(CallbackInfo ci) {
        this.vanadium$locateRequests = new LocateRequests();
    }

    @Override
    public LocateRequests vanadium$locateRequests() {
        return this.vanadium$locateRequests;
    }

    @Inject(method = "waitUntilNextTick", at = @At("HEAD"))
    private void vanadium$visitSearches(CallbackInfo ci) {
        this.vanadium$locateRequests.visitAll();
    }

    /** Also after a crash. */
    @Inject(method = "stopServer", at = @At("HEAD"))
    private void vanadium$endSearches(CallbackInfo ci) {
        this.vanadium$locateRequests.close();
    }
}
