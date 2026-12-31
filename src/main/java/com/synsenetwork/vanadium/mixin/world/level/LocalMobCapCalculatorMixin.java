package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.collections.ConcurrentLongObjectMap;
import com.synsenetwork.vanadium.spawning.LocalMobCapAccess;
import com.synsenetwork.vanadium.spawning.SpawnPreparation;
import com.synsenetwork.vanadium.spawning.SpawningPlayerSnapshot;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Makes {@link LocalMobCapCalculator}'s per-chunk player cache and per-player cap map lock-free for parallel
 * spawning, and replaces the per-chunk cache with a snapshot of the players while {@code fastPaths} is on.
 *
 * <p>Snapshot: with at most {@value SpawningPlayerSnapshot#MAX_PLAYERS} players, {@code addMob} and {@code canSpawn}
 * test vanilla's squared distance ({@code < 16384}, from the chunk's centre) against the positions captured with the
 * calculator, and keep each player's counts in a dense array beside {@code playerMobCounts}. Vanilla's lists also
 * require the natural-spawn counter to place a player within 8 chunks, which a player within 128 blocks of the
 * centre always is, so the answers are vanilla's (the live player checks compare them). Players do not move between
 * {@code createState} and the end of the spawning stage. This replaced an {@code ImmutableList} per chunk and the
 * 8,192-slot map per tick: +9.5% TPS in the mixed bench (ea52936, 4/4 blocks). Anything that writes
 * {@code playersNearChunk} directly (the spawn checks do) or {@code fastPaths} off falls back to the cache.
 *
 * <p>Cache: it holds one entry per chunk that a spawn check or a counted mob asks about: the spawning chunks, all
 * within the natural-spawn counter's 8 chunks of a player, and the chunks of counted mobs, which despawn beyond
 * 128 blocks. The level's natural-spawn chunk count (which {@code tickChunks} has just updated) sizes it, so a
 * dimension without players gets JCTools' minimum table. Pre-sizing it and using {@code get} + {@code putIfAbsent}
 * avoids {@code ConcurrentHashMap.computeIfAbsent} bin locks, resize contention and capturing lambdas. The
 * overworld's 8,192 slots in the mixed bench (input about 1,800, at most 1,362 entries) are on purpose: with room
 * under the global caps every spawning chunk is queried, and JCTools grows a table that is half full.
 *
 * <p>{@code canSpawn} walks the cached player list by index instead of through vanilla's iterator (an
 * {@code ImmutableList} iterator per call): the same players in the same order, the same cap test and early exit.
 * Vanilla's method runs instead while {@code fastPaths} is off.
 */
@Mixin(LocalMobCapCalculator.class)
public abstract class LocalMobCapCalculatorMixin implements LocalMobCapAccess {
    @Shadow
    @Final
    @Mutable
    private Long2ObjectMap<List<ServerPlayer>> playersNearChunk;

    @Shadow
    @Final
    @Mutable
    private Map<ServerPlayer, LocalMobCapCalculator.MobCounts> playerMobCounts;

    @Shadow
    @Final
    private ChunkMap chunkMap;

    @Unique
    private @Nullable SpawningPlayerSnapshot vanadium$snapshot;

    @Unique
    private @Nullable AtomicReferenceArray<LocalMobCapCalculator.MobCounts> vanadium$snapshotCounts;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$installConcurrentMaps(CallbackInfo ci) {
        Long2ObjectMap<List<ServerPlayer>> shared = SpawnPreparation.sharedPlayersNear();
        if (shared != null) {
            // A counting job's calculator, made on a worker: reuse the caller's map and player snapshot.
            this.playersNearChunk = shared;
            this.vanadium$snapshot = SpawnPreparation.sharedPlayerSnapshot();
        } else {
            SpawningPlayerSnapshot captured = Vanadium.config().fastPaths && this.chunkMap != null
                    ? SpawningPlayerSnapshot.capture(this.chunkMap)
                    : null;
            this.vanadium$snapshot = captured;
            int expected = captured != null || this.chunkMap == null
                    ? 0
                    : this.chunkMap.getDistanceManager().getNaturalSpawnChunkCount();
            this.playersNearChunk = new ConcurrentLongObjectMap<>(expected);
        }
        if (this.vanadium$snapshot != null && this.vanadium$snapshot.count > 0) {
            this.vanadium$snapshotCounts = new AtomicReferenceArray<>(this.vanadium$snapshot.count);
        }
        this.playerMobCounts = new ConcurrentHashMap<>();
    }

    @Override
    public @Nullable SpawningPlayerSnapshot vanadium$playerSnapshot() {
        return this.vanadium$snapshot;
    }

    @Override
    public void vanadium$syncSnapshotCounts() {
        SpawningPlayerSnapshot snapshot = this.vanadium$snapshot;
        AtomicReferenceArray<LocalMobCapCalculator.MobCounts> array = this.vanadium$snapshotCounts;
        if (snapshot == null || array == null) {
            return;
        }

        ServerPlayer[] players = snapshot.players;
        for (int i = 0, count = snapshot.count; i < count; i++) {
            LocalMobCapCalculator.MobCounts counts = this.playerMobCounts.get(players[i]);
            if (counts != null) {
                array.set(i, counts);
            }
        }
    }

    /**
     * @author Vanadium
     * @reason Lock-free read-through cache lookup without holding a map bin lock across
     *         {@link ChunkMap#getPlayersCloseForSpawning(ChunkPos)} or allocating a capturing lambda.
     */
    @Overwrite
    private List<ServerPlayer> getPlayersNear(ChunkPos pos) {
        long key = pos.pack();
        List<ServerPlayer> cached = this.playersNearChunk.get(key);
        if (cached != null) {
            return cached;
        }

        List<ServerPlayer> computed = this.chunkMap.getPlayersCloseForSpawning(pos);
        List<ServerPlayer> existing = this.playersNearChunk.putIfAbsent(key, computed);
        return existing != null ? existing : computed;
    }

    @WrapMethod(method = "addMob")
    private void vanadium$addMob(ChunkPos pos, MobCategory category, Operation<Void> original) {
        SpawningPlayerSnapshot snapshot = this.vanadium$snapshot;
        if (snapshot != null && Vanadium.config().fastPaths && this.playersNearChunk.isEmpty()) {
            this.vanadium$addMobSnapshot(snapshot, pos, category);
            return;
        }

        original.call(pos, category);
    }

    @Unique
    private void vanadium$addMobSnapshot(SpawningPlayerSnapshot snapshot, ChunkPos pos, MobCategory category) {
        int count = snapshot.count;
        if (count == 0) {
            return;
        }

        double cx = (double) ((pos.x() << 4) + 8);
        double cz = (double) ((pos.z() << 4) + 8);
        double[] xs = snapshot.xs;
        double[] zs = snapshot.zs;
        AtomicReferenceArray<LocalMobCapCalculator.MobCounts> array = this.vanadium$snapshotCounts;
        for (int i = 0; i < count; i++) {
            double dx = cx - xs[i];
            double dz = cz - zs[i];
            if (dx * dx + dz * dz < SpawningPlayerSnapshot.SPAWN_DISTANCE_SQR) {
                LocalMobCapCalculator.MobCounts counts = array.get(i);
                if (counts == null) {
                    counts = this.vanadium$initSnapshotCounts(snapshot.players[i], array, i);
                }
                counts.add(category);
            }
        }
    }

    @Unique
    private LocalMobCapCalculator.MobCounts vanadium$initSnapshotCounts(
            ServerPlayer player, AtomicReferenceArray<LocalMobCapCalculator.MobCounts> array, int index) {
        LocalMobCapCalculator.MobCounts counts = this.playerMobCounts.get(player);
        if (counts == null) {
            LocalMobCapCalculator.MobCounts created = new LocalMobCapCalculator.MobCounts();
            LocalMobCapCalculator.MobCounts existing = this.playerMobCounts.putIfAbsent(player, created);
            counts = existing != null ? existing : created;
        }
        array.set(index, counts);
        return counts;
    }

    @WrapMethod(method = "canSpawn")
    private boolean vanadium$canSpawn(MobCategory category, ChunkPos pos, Operation<Boolean> original) {
        if (!Vanadium.config().fastPaths) {
            return original.call(category, pos);
        }
        return this.vanadium$anyPlayerBelowCap(category, pos);
    }

    @Unique
    private boolean vanadium$anyPlayerBelowCap(MobCategory category, ChunkPos pos) {
        SpawningPlayerSnapshot snapshot = this.vanadium$snapshot;
        if (snapshot != null && this.playersNearChunk.isEmpty()) {
            int count = snapshot.count;
            if (count == 0) {
                return false;
            }

            double cx = (double) ((pos.x() << 4) + 8);
            double cz = (double) ((pos.z() << 4) + 8);
            double[] xs = snapshot.xs;
            double[] zs = snapshot.zs;
            AtomicReferenceArray<LocalMobCapCalculator.MobCounts> array = this.vanadium$snapshotCounts;
            for (int i = 0; i < count; i++) {
                double dx = cx - xs[i];
                double dz = cz - zs[i];
                if (dx * dx + dz * dz < SpawningPlayerSnapshot.SPAWN_DISTANCE_SQR) {
                    LocalMobCapCalculator.MobCounts counts = array.get(i);
                    if (counts == null || counts.canSpawn(category)) {
                        return true;
                    }
                }
            }
            return false;
        }

        List<ServerPlayer> players = this.getPlayersNear(pos);
        for (int i = 0, size = players.size(); i < size; i++) {
            LocalMobCapCalculator.MobCounts counts = this.playerMobCounts.get(players.get(i));
            if (counts == null || counts.canSpawn(category)) {
                return true;
            }
        }
        return false;
    }
}
