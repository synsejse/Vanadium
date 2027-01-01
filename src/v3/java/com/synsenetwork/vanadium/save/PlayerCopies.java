package com.synsenetwork.vanadium.save;

import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import net.minecraft.server.players.PlayerList;

import java.util.concurrent.CompletableFuture;

/** The data, statistics and advancements of everybody online, and of those who have left and aren't written yet. */
record PlayerCopies(PlayerList players, PlayerFiles files) implements FlushPart {
    @Override
    public String name() {
        return "the players";
    }

    @Override
    public void begin() {
        this.players.saveAll();
    }

    @Override
    public CompletableFuture<?> finishWrites() {
        return this.files.startFlush();
    }
}
