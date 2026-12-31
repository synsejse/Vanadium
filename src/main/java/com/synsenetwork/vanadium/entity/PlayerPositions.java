package com.synsenetwork.vanadium.entity;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Predicate;

/**
 * A level's players and where they were when a step of the frame began. Every mob asks in most of its ticks who is
 * nearest (to despawn, follow, look or attack), and vanilla puts the question to every player: whether they hold wheat,
 * can be seen and so on, and only then how far they are. With 250 players and 2,000 mobs that took a fifth of the
 * entity wave (crowd bench, 2026-12-31). Here the distance comes first, from an array, and only a player nearer than
 * the best so far is asked the rest.
 *
 * <p>The level has one while spawning, entities and block entities run ({@link PlayerPositionsAccess}); otherwise
 * vanilla's methods answer. A player who moves meanwhile is found where they were.
 */
public final class PlayerPositions {
    /** {@code TargetingConditions} never tests a shorter one. */
    private static final double LEAST_RANGE = 2;

    /** Vanilla's 128 blocks around a player in which mobs spawn, squared. */
    private static final double SPAWN_DISTANCE_SQR = 16384;

    private final ServerPlayer[] players;
    private final double[] xs;
    private final double[] ys;
    private final double[] zs;

    public PlayerPositions(List<ServerPlayer> players) {
        this.players = players.toArray(new ServerPlayer[0]);
        this.xs = new double[this.players.length];
        this.ys = new double[this.players.length];
        this.zs = new double[this.players.length];
        for (int i = 0; i < this.players.length; i++) {
            this.xs[i] = this.players[i].getX();
            this.ys[i] = this.players[i].getY();
            this.zs[i] = this.players[i].getZ();
        }
    }

    /** How many players there are, spectators included; their indices are from 0 on. */
    public int count() {
        return this.players.length;
    }

    /**
     * {@code ChunkMap.getPlayersCloseForSpawning}, one after the other: the index, {@code from} or higher, of the next
     * player for whom mobs spawn in the chunk, or -1. Vanilla also wants its natural-spawn counter to place a player
     * within 8 chunks of it, which it does for everyone that close, so the players are vanilla's (the live player
     * checks compare what follows from them).
     */
    public int nextCloseForSpawning(int from, int chunkX, int chunkZ) {
        double[] xs = this.xs;
        double[] zs = this.zs;
        double x = SectionPos.sectionToBlockCoord(chunkX, 8);
        double z = SectionPos.sectionToBlockCoord(chunkZ, 8);
        for (int i = from; i < xs.length; i++) {
            double dx = xs[i] - x;
            double dz = zs[i] - z;
            if (dx * dx + dz * dz < SPAWN_DISTANCE_SQR && !this.players[i].isSpectator()) {
                return i;
            }
        }
        return -1;
    }

    /** {@code EntityGetter.getNearestPlayer}: any distance is in a negative {@code range}. */
    public @Nullable ServerPlayer nearest(double x, double y, double z, double range,
                                          @Nullable Predicate<Entity> accepts) {
        double best = range < 0 ? Double.POSITIVE_INFINITY : range * range;
        ServerPlayer nearest = null;
        for (int i = 0; i < this.players.length; i++) {
            double distance = this.distanceSqr(i, x, y, z);
            if (distance >= best || accepts != null && !accepts.test(this.players[i])) {
                continue;
            }

            best = distance;
            nearest = this.players[i];
        }
        return nearest;
    }

    /**
     * {@code ServerEntityGetter.getNearestPlayer}: the nearest to a point of those who meet {@code conditions}, whose
     * range is measured from {@code source}.
     */
    public @Nullable ServerPlayer nearest(ServerLevel level, TargetingConditions conditions,
                                          @Nullable LivingEntity source, double x, double y, double z) {
        boolean limited = source != null && conditions.range > 0 && !ConspicuousItems.exist();
        double reach = limited ? Math.max(conditions.range, LEAST_RANGE) : 0;
        double best = Double.POSITIVE_INFINITY;
        ServerPlayer nearest = null;
        for (int i = 0; i < this.players.length; i++) {
            double distance = this.distanceSqr(i, x, y, z);
            if (distance >= best) {
                continue;
            }
            if (limited && this.distanceSqr(i, source.getX(), source.getY(), source.getZ()) > reach * reach) {
                continue;
            }
            if (!conditions.test(level, source, this.players[i])) {
                continue;
            }

            best = distance;
            nearest = this.players[i];
        }
        return nearest;
    }

    /** {@code EntityGetter.hasNearbyAlivePlayer}. */
    public boolean hasAliveWithin(double x, double y, double z, double range) {
        for (int i = 0; i < this.players.length; i++) {
            if (range >= 0 && this.distanceSqr(i, x, y, z) >= range * range) {
                continue;
            }
            if (!this.players[i].isSpectator() && this.players[i].isAlive()) {
                return true;
            }
        }
        return false;
    }

    private double distanceSqr(int player, double x, double y, double z) {
        double dx = this.xs[player] - x;
        double dy = this.ys[player] - y;
        double dz = this.zs[player] - z;
        return dx * dx + dy * dy + dz * dz;
    }
}
