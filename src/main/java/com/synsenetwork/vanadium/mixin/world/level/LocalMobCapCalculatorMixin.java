package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.collections.ConcurrentLongObjectMap;
import com.synsenetwork.vanadium.spawning.SpawnPreparation;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Makes {@link LocalMobCapCalculator}'s per-chunk player cache and per-player cap map lock-free for parallel
 * spawning. Pre-sizing {@code playersNearChunk} and using {@code get} + {@code putIfAbsent} avoids
 * {@code ConcurrentHashMap.computeIfAbsent} bin locks, table-resize contention, and capturing lambdas when many
 * spawn workers query nearby players concurrently.
 *
 * <p>The cache holds one entry per chunk that a spawn check or a counted mob asks about: the spawning chunks, all
 * within the natural-spawn counter's 8 chunks of a player, and the chunks of counted mobs, which despawn beyond
 * 128 blocks. The level's natural-spawn chunk count (which {@code tickChunks} has just updated) sizes it, so a
 * dimension without players gets JCTools' minimum table: the earlier size, the loaded chunk count, gave the empty
 * Nether and End 2,048 slots every tick in the mixed bench (9ddf48f, 8 players at 4 bases). The overworld keeps its
 * 8,192 slots there (input about 1,800, at most 1,362 entries) on purpose: the bench fills only two thirds of the
 * spawning chunks because its global caps are reached, but with room under the caps every spawning chunk is queried,
 * and JCTools grows a table that is half full under concurrent puts. A larger workload still grows it lock-free.
 *
 * <p>{@code canSpawn}, which natural spawning calls for every spawning chunk and category, walks the cached player
 * list by index instead of through vanilla's iterator (an {@code ImmutableList} iterator per call, 1.1% of sampled
 * bytes in the dense mixed bench at 9ddf48f): the same players in the same order, the same cap test and early exit.
 * Vanilla's method runs instead while {@code fastPaths} is off.
 */
@Mixin(LocalMobCapCalculator.class)
public abstract class LocalMobCapCalculatorMixin {
    @Shadow @Final @Mutable private Long2ObjectMap<List<ServerPlayer>> playersNearChunk;
    @Shadow @Final @Mutable private Map<ServerPlayer, LocalMobCapCalculator.MobCounts> playerMobCounts;
    @Shadow @Final private ChunkMap chunkMap;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$installConcurrentMaps(CallbackInfo ci) {
        Long2ObjectMap<List<ServerPlayer>> shared = SpawnPreparation.sharedPlayersNear();
        if (shared != null) {
            // A counting job's calculator, made on a worker: the caller's map is already sized.
            this.playersNearChunk = shared;
        } else {
            int expected = this.chunkMap != null ? this.chunkMap.getDistanceManager().getNaturalSpawnChunkCount() : 0;
            this.playersNearChunk = new ConcurrentLongObjectMap<>(expected);
        }
        this.playerMobCounts = new ConcurrentHashMap<>();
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
        if (cached != null) return cached;
        List<ServerPlayer> computed = this.chunkMap.getPlayersCloseForSpawning(pos);
        List<ServerPlayer> existing = this.playersNearChunk.putIfAbsent(key, computed);
        return existing != null ? existing : computed;
    }

    @WrapMethod(method = "canSpawn")
    private boolean vanadium$canSpawn(MobCategory category, ChunkPos pos, Operation<Boolean> original) {
        if (!Vanadium.config.fastPaths) {
            return original.call(category, pos);
        }
        return this.vanadium$anyPlayerBelowCap(category, pos);
    }

    /** The cached lists are vanilla's {@code getPlayersCloseForSpawning} results: random-access immutable lists. */
    @Unique
    private boolean vanadium$anyPlayerBelowCap(MobCategory category, ChunkPos pos) {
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
