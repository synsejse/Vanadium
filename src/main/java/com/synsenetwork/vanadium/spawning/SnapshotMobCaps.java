package com.synsenetwork.vanadium.spawning;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * How many mobs are near each player of a {@link SpawningPlayerSnapshot}, for one {@link LocalMobCapCalculator}. A
 * player is near a chunk within vanilla's 128 blocks of its centre. Vanilla also wants the natural-spawn counter to
 * place them within 8 chunks of it, which it does for everyone that near, so the answers are vanilla's (the live player
 * checks compare them). Any thread.
 */
public final class SnapshotMobCaps {
    private final SpawningPlayerSnapshot snapshot;

    /** The calculator's own map, which others read. */
    private final Map<ServerPlayer, LocalMobCapCalculator.MobCounts> countsByPlayer;

    /** The same counts by the player's index in the snapshot; null for a player no mob was counted for yet. */
    private final AtomicReferenceArray<LocalMobCapCalculator.MobCounts> counts;

    public SnapshotMobCaps(SpawningPlayerSnapshot snapshot,
                           Map<ServerPlayer, LocalMobCapCalculator.MobCounts> countsByPlayer) {
        this.snapshot = snapshot;
        this.countsByPlayer = countsByPlayer;
        this.counts = new AtomicReferenceArray<>(snapshot.players().length);
    }

    public SpawningPlayerSnapshot snapshot() {
        return this.snapshot;
    }

    /** Counts a mob in {@code chunk} for every player near it. */
    public void addMob(ChunkPos chunk, MobCategory category) {
        double centerX = chunk.getMiddleBlockX();
        double centerZ = chunk.getMiddleBlockZ();
        double[] x = this.snapshot.x();
        double[] z = this.snapshot.z();
        for (int i = 0; i < x.length; i++) {
            double dx = centerX - x[i];
            double dz = centerZ - z[i];
            if (dx * dx + dz * dz < SpawningPlayerSnapshot.SPAWN_DISTANCE_SQR) {
                this.countsOf(i).add(category);
            }
        }
    }

    /** Whether some player near {@code chunk} has fewer mobs of {@code category} around them than they may have. */
    public boolean canSpawn(MobCategory category, ChunkPos chunk) {
        double centerX = chunk.getMiddleBlockX();
        double centerZ = chunk.getMiddleBlockZ();
        double[] x = this.snapshot.x();
        double[] z = this.snapshot.z();
        for (int i = 0; i < x.length; i++) {
            double dx = centerX - x[i];
            double dz = centerZ - z[i];
            if (dx * dx + dz * dz < SpawningPlayerSnapshot.SPAWN_DISTANCE_SQR) {
                LocalMobCapCalculator.MobCounts counts = this.counts.get(i);
                if (counts == null || counts.canSpawn(category)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** After somebody else wrote to the calculator's map. */
    public void sync() {
        ServerPlayer[] players = this.snapshot.players();
        for (int i = 0; i < players.length; i++) {
            LocalMobCapCalculator.MobCounts counts = this.countsByPlayer.get(players[i]);
            if (counts != null) {
                this.counts.set(i, counts);
            }
        }
    }

    private LocalMobCapCalculator.MobCounts countsOf(int index) {
        LocalMobCapCalculator.MobCounts counts = this.counts.get(index);
        if (counts != null) {
            return counts;
        }

        ServerPlayer player = this.snapshot.players()[index];
        counts = this.countsByPlayer.get(player);
        if (counts == null) {
            LocalMobCapCalculator.MobCounts created = new LocalMobCapCalculator.MobCounts();
            LocalMobCapCalculator.MobCounts existing = this.countsByPlayer.putIfAbsent(player, created);
            counts = existing == null ? created : existing;
        }
        this.counts.set(index, counts);
        return counts;
    }
}
