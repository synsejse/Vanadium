package com.synsenetwork.vanadium.save;

import net.minecraft.server.dedicated.DedicatedServer;

/** A dedicated server's {@link ClientCalls}, which it has from its constructor on. */
public interface ClientCallsAccess {
    ClientCalls vanadium$clientCalls();

    static ClientCalls of(DedicatedServer server) {
        return ((ClientCallsAccess) server).vanadium$clientCalls();
    }
}
