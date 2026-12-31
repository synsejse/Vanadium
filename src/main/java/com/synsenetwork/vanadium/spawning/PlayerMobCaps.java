package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.entity.PlayerPositions;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * How many mobs are near each player, and so whether more may spawn near them, for one {@link LocalMobCapCalculator}.
 * Vanilla makes a list of the players near every chunk and finds each player's counts in a map. Testing all distances
 * again for every question takes less time, with 8 players and with 250, together and apart (simulated, 2026-12-31).
 * Any thread.
 */
public final class PlayerMobCaps {
    private final PlayerPositions players;

    /** One player after the other for each category, by its ordinal. */
    private final AtomicIntegerArray counts;

    public PlayerMobCaps(PlayerPositions players) {
        this.players = players;
        this.counts = new AtomicIntegerArray(MobCategory.values().length * players.count());
    }

    /** Counts a mob in {@code chunk} for every player near it. */
    public void addMob(ChunkPos chunk, MobCategory category) {
        int first = category.ordinal() * this.players.count();
        int player = this.players.nextCloseForSpawning(0, chunk.x(), chunk.z());
        while (player >= 0) {
            this.counts.getAndIncrement(first + player);
            player = this.players.nextCloseForSpawning(player + 1, chunk.x(), chunk.z());
        }
    }

    /** Whether some player near {@code chunk} has fewer mobs of {@code category} around them than they may have. */
    public boolean canSpawn(MobCategory category, ChunkPos chunk) {
        int first = category.ordinal() * this.players.count();
        int player = this.players.nextCloseForSpawning(0, chunk.x(), chunk.z());
        while (player >= 0) {
            if (this.counts.get(first + player) < category.getMaxInstancesPerChunk()) {
                return true;
            }

            player = this.players.nextCloseForSpawning(player + 1, chunk.x(), chunk.z());
        }
        return false;
    }

    /** Adds what others counted for the same players. */
    void add(PlayerMobCaps others) {
        for (int i = 0; i < this.counts.length(); i++) {
            this.counts.addAndGet(i, others.counts.get(i));
        }
    }

    /** For the live checks: how many mobs of {@code category} are near the player with this index. */
    public int count(MobCategory category, int player) {
        return this.counts.get(category.ordinal() * this.players.count() + player);
    }
}
