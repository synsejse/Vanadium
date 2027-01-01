package com.synsenetwork.vanadium.save;

import net.minecraft.server.MinecraftServer;

/** A Minecraft server's {@link SaveFailures}, which it has from its constructor on. */
public interface SaveFailuresAccess {
    SaveFailures vanadium$saveFailures();

    static SaveFailures of(MinecraftServer server) {
        return ((SaveFailuresAccess) server).vanadium$saveFailures();
    }
}
