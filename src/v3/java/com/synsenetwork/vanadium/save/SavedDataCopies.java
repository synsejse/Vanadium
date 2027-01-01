package com.synsenetwork.vanadium.save;

import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.scores.ScoreboardSaveData;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** The {@code data} folder of one level, or of the server: maps, raids, game rules, the scoreboard and the like. */
final class SavedDataCopies implements FlushPart {
    private final String name;
    private final SavedDataStorage storage;

    /** Null for a level's. */
    private final @Nullable ServerScoreboard scoreboard;

    /** Null before {@link #begin}. */
    private @Nullable CompletableFuture<Void> writes;

    SavedDataCopies(String name, SavedDataStorage storage) {
        this(name, storage, null);
    }

    /** @param scoreboard has to be put into the storage before each save */
    SavedDataCopies(String name, SavedDataStorage storage, @Nullable ServerScoreboard scoreboard) {
        this.name = name;
        this.storage = storage;
        this.scoreboard = scoreboard;
    }

    @Override
    public String name() {
        return this.name;
    }

    @Override
    public void begin() {
        if (this.scoreboard != null) {
            this.scoreboard.storeToSaveDataIfDirty(this.storage.computeIfAbsent(ScoreboardSaveData.TYPE));
        }
        this.writes = ((SavedDataAccess) this.storage).vanadium$startFlush();
    }

    @Override
    public CompletableFuture<?> finishWrites() {
        return Objects.requireNonNull(this.writes);
    }
}
