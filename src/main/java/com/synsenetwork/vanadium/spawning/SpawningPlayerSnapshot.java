package com.synsenetwork.vanadium.spawning;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Set;

/**
 * Where a level's players are, spectators apart, for one tick's natural-spawn count and spawning wave: between
 * {@code NaturalSpawner.createState} and the end of the spawning stage nobody moves, joins or leaves. With it
 * {@link SnapshotMobCaps} measures distances in arrays, where vanilla builds a list of players for every chunk.
 *
 * @param x where they are, in blocks, by the same index as {@code players}
 */
public record SpawningPlayerSnapshot(ServerPlayer[] players, double[] x, double[] z) {
    /**
     * Every lookup tests every player, so with many of them the lists per chunk, each made once, are cheaper. The limit
     * is not measured; the mixed bench has 8 players.
     */
    public static final int MAX_PLAYERS = 64;

    /** Vanilla's 128 blocks around a player in which mobs spawn, squared. */
    public static final double SPAWN_DISTANCE_SQR = 16384.0;

    /** Null if there are more than {@link #MAX_PLAYERS}. */
    public static @Nullable SpawningPlayerSnapshot capture(ChunkMap chunkMap) {
        Set<ServerPlayer> all = chunkMap.playerMap.getAllPlayers();
        if (all.size() > MAX_PLAYERS) {
            return null;
        }

        ServerPlayer[] players = new ServerPlayer[all.size()];
        double[] x = new double[players.length];
        double[] z = new double[players.length];
        int count = 0;
        for (ServerPlayer player : all) {
            if (player.isSpectator()) {
                continue;
            }

            players[count] = player;
            x[count] = player.getX();
            z[count] = player.getZ();
            count++;
        }
        if (count == players.length) {
            return new SpawningPlayerSnapshot(players, x, z);
        }
        return new SpawningPlayerSnapshot(
                Arrays.copyOf(players, count), Arrays.copyOf(x, count), Arrays.copyOf(z, count));
    }
}
