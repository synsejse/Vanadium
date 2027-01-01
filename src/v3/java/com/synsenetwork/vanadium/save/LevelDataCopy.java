package com.synsenetwork.vanadium.save;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** {@code level.dat}. Its {@link LevelFile} also does the check for a full disk that Minecraft ends a save with. */
final class LevelDataCopy implements FlushPart {
    private final MinecraftServer server;
    private final LevelStorageAccess storage;

    /** Null before {@link #begin}. */
    private @Nullable CompletableFuture<Void> write;

    LevelDataCopy(MinecraftServer server, LevelStorageAccess storage) {
        this.server = server;
        this.storage = storage;
    }

    @Override
    public String name() {
        return "level.dat";
    }

    /** Hands the copy over at once. Later, it could replace that of a save that came after it. */
    @Override
    public void begin() {
        LevelFile file = Objects.requireNonNull(((LevelDataAccess) this.storage).vanadium$levelFile(),
                "the server has given up its world");
        // A dedicated server has no player of its own to put in.
        this.write = file.save(this.server.getWorldData(), null);
    }

    @Override
    public CompletableFuture<?> finishWrites() {
        return Objects.requireNonNull(this.write);
    }
}
