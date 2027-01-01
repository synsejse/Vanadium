package com.synsenetwork.vanadium.save;

import net.minecraft.server.MinecraftServer;

/** A Minecraft server's {@link WorldSaves}, which it has from its constructor on. */
public interface WorldSavesAccess {
    WorldSaves vanadium$worldSaves();

    static WorldSaves of(MinecraftServer server) {
        return ((WorldSavesAccess) server).vanadium$worldSaves();
    }
}
