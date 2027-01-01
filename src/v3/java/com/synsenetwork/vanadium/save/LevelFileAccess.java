package com.synsenetwork.vanadium.save;

import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

/** A Minecraft server's {@link LevelFile}. */
public interface LevelFileAccess {
    /** Null once the server has given up its world. */
    @Nullable LevelFile vanadium$levelFile();

    static @Nullable LevelFile of(MinecraftServer server) {
        return ((LevelFileAccess) server).vanadium$levelFile();
    }
}
