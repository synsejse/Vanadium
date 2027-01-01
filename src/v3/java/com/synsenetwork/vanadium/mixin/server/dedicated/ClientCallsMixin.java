package com.synsenetwork.vanadium.mixin.server.dedicated;

import com.synsenetwork.vanadium.save.ClientCalls;
import com.synsenetwork.vanadium.save.ClientCallsAccess;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Owns the server's {@link ClientCalls}. Vanilla never answers what is still in its queue at the end, and waits for
 * the threads of those clients. What comes even later it runs on the client's own thread.
 */
@Mixin(DedicatedServer.class)
public abstract class ClientCallsMixin implements ClientCallsAccess {
    @Unique
    private ClientCalls vanadium$clientCalls;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createClientCalls(CallbackInfo ci) {
        DedicatedServer server = (DedicatedServer) (Object) this;
        // Not execute, which runs the task at once if the server has stopped.
        this.vanadium$clientCalls = new ClientCalls(server.getRunningThread(),
                call -> server.schedule(server.wrapRunnable(call)));
    }

    @Override
    public ClientCalls vanadium$clientCalls() {
        return this.vanadium$clientCalls;
    }

    /** Before anything of the stop, which still runs tasks while it waits for chunks. */
    @Inject(method = "stopServer", at = @At("HEAD"))
    private void vanadium$closeClientCalls(CallbackInfo ci) {
        this.vanadium$clientCalls.close();
    }
}
