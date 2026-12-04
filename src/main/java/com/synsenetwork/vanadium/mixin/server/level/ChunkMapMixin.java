package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.collections.ConcurrentLongSet;
import com.synsenetwork.vanadium.collections.ConcurrentIntObjectMap;
import com.synsenetwork.vanadium.spawning.SpawningPlayerSnapshot;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tracking.NearbyTrackers;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.PlayerMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow
    @Final
    @Mutable
    private Int2ObjectMap<ChunkMap.TrackedEntity> entityMap;

    @Shadow
    @Final
    @Mutable
    private List<ChunkGenerationTask> pendingGenerationTasks;

    @Shadow
    @Final
    @Mutable
    LongSet toDrop;

    @Shadow
    @Final
    private LongSet chunksToEagerlySave;

    @Shadow
    @Final
    ServerLevel level;

    @Shadow
    @Final
    private PlayerMap playerMap;

    @Shadow
    public abstract DistanceManager getDistanceManager();

    @Shadow
    private void updateChunkTracking(ServerPlayer player) {
        throw new AssertionError();
    }

    @Unique
    private final ConcurrentLinkedQueue<ChunkPos> vanadium$dirtyChunks = new ConcurrentLinkedQueue<>();

    @Unique
    private final NearbyTrackers vanadium$nearbyTrackers = new NearbyTrackers();

    @Unique
    private double[] vanadium$spawnPlayerX = new double[16];

    @Unique
    private double[] vanadium$spawnPlayerZ = new double[16];

    @Inject(method = "<init>", at = @At("RETURN"))
    private void installConcurrentCollections(CallbackInfo ci) {
        entityMap = new ConcurrentIntObjectMap<>();
        pendingGenerationTasks = new CopyOnWriteArrayList<>();
        toDrop = new ConcurrentLongSet();
    }

    @Inject(method = "setChunkUnsaved", at = @At("HEAD"), cancellable = true)
    private void queueDirtyChunk(ChunkPos pos, CallbackInfo ci) {
        vanadium$dirtyChunks.add(pos);
        ci.cancel();
    }

    /** Only the server thread touches vanilla's ordered save set; workers never wait for saving. */
    @Inject(method = {"tick(Ljava/util/function/BooleanSupplier;)V", "saveChunksEagerly"}, at = @At("HEAD"))
    private void collectDirtyChunks(BooleanSupplier haveTime, CallbackInfo ci) {
        ChunkPos pos;
        while ((pos = vanadium$dirtyChunks.poll()) != null) {
            chunksToEagerlySave.add(pos.pack());
        }
    }

    /** Only player joins/leaves touch {@code playerMap}/distance tracking; non-player entities use lock-free maps and queues. */
    @WrapMethod(method = "addEntity")
    private void synchronizeAddEntity(Entity entity, Operation<Void> original) {
        if (entity instanceof ServerPlayer) {
            synchronized (this) {
                original.call(entity);
            }
            return;
        }
        original.call(entity);
    }

    @WrapMethod(method = "removeEntity")
    private void synchronizeRemoveEntity(Entity entity, Operation<Void> original) {
        if (entity instanceof ServerPlayer) {
            synchronized (this) {
                original.call(entity);
            }
            return;
        }
        original.call(entity);
    }

    /**
     * Runs entity tracking as a flat parallel TRACKING wave driven by the {@link NearbyTrackers}
     * area-map index instead of vanilla's O(entities x players) scans. Each tracker owns a unique
     * task, so no region isolation is needed.
     */
    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void vanadium$parallelTracking(CallbackInfo ci) {
        if (!Vanadium.config.enabled || !Vanadium.config.parallelTracking) {
            return;
        }
        Vanadium.scheduler.begin(Stage.TRACKING);
        for (ServerPlayer player : this.playerMap.getAllPlayers()) {
            this.updateChunkTracking(player);
        }
        this.vanadium$nearbyTrackers.tick(this.level.players(), this.getDistanceManager());
        ci.cancel();
    }

    /**
     * Registers new trackers with the index. Runs in both config modes: add() performs the
     * same initial per-player visibility pass vanilla did here, and always-on registration
     * keeps the index warm so parallelTracking can be toggled live.
     */
    @Redirect(method = "addEntity", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap$TrackedEntity;updatePlayers(Ljava/util/List;)V"))
    private void vanadium$registerTracker(ChunkMap.TrackedEntity tracker, List<ServerPlayer> players) {
        this.vanadium$nearbyTrackers.add(tracker, players);
    }

    @Redirect(method = "removeEntity", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap$TrackedEntity;broadcastRemoved()V"))
    private void vanadium$unregisterTracker(ChunkMap.TrackedEntity tracker) {
        this.vanadium$nearbyTrackers.remove(tracker);
        tracker.broadcastRemoved();
    }

    /**
     * Snapshots non-spectator player coordinates once and reads {@code BLOCK_TICKING} chunks directly from
     * {@link ParallelChunkCache}, skipping {@code visibleChunkMap.get} and per-chunk player-set iteration.
     */
    @WrapMethod(method = "collectSpawningChunks")
    private void vanadium$collectSpawningChunks(List<LevelChunk> output, Operation<Void> original) {
        if (Vanadium.config.fastPaths
                && this.level.getChunkSource() instanceof ParallelChunkCache cache
                && cache.isTrackingTickingChunks()) {
            this.vanadium$collectSpawningChunksFast(output, cache);
            return;
        }
        original.call(output);
    }

    @Unique
    private void vanadium$collectSpawningChunksFast(List<LevelChunk> output, ParallelChunkCache cache) {
        int playerCount = 0;
        double[] xs = this.vanadium$spawnPlayerX;
        double[] zs = this.vanadium$spawnPlayerZ;
        for (ServerPlayer player : this.playerMap.getAllPlayers()) {
            if (player.isSpectator()) continue;
            if (playerCount == xs.length) {
                int grown = xs.length * 2;
                xs = java.util.Arrays.copyOf(xs, grown);
                zs = java.util.Arrays.copyOf(zs, grown);
                this.vanadium$spawnPlayerX = xs;
                this.vanadium$spawnPlayerZ = zs;
            }
            xs[playerCount] = player.getX();
            zs[playerCount] = player.getZ();
            playerCount++;
        }
        if (playerCount == 0) return;
        LongIterator candidates = this.getDistanceManager().getSpawnCandidateChunks();
        while (candidates.hasNext()) {
            long packed = candidates.nextLong();
            LevelChunk chunk = cache.getTickingChunkNow(packed);
            if (chunk == null) continue;
            double cx = (double) ((ChunkPos.getX(packed) << 4) + 8);
            double cz = (double) ((ChunkPos.getZ(packed) << 4) + 8);
            for (int i = 0; i < playerCount; i++) {
                double dx = cx - xs[i];
                double dz = cz - zs[i];
                if (dx * dx + dz * dz < SpawningPlayerSnapshot.SPAWN_DISTANCE_SQR) {
                    output.add(chunk);
                    break;
                }
            }
        }
    }

    /**
     * Reads published {@code BLOCK_TICKING} chunks from {@link ParallelChunkCache} instead of C2ME's
     * {@code getTickingChunk()}, which synchronizes on {@code ItemHolder} and allocates a wrapper
     * {@code CompletableFuture} per chunk on every tick.
     */
    @Redirect(method = "collectSpawningChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkHolder;getTickingChunk()Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk vanadium$fastTickingChunk(ChunkHolder holder) {
        if (this.level.getChunkSource() instanceof ParallelChunkCache cache && cache.isTrackingTickingChunks()) {
            return cache.getTickingChunkNow(holder.getPos().pack());
        }
        return holder.getTickingChunk();
    }

    /**
     * Kills the full-tracker scans on player join/leave/move when the index is live — the
     * per-tick diff (and add()'s load-time pass) covers them. Vanilla behavior when off.
     */
    @Redirect(method = {"addEntity", "removeEntity", "move"}, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<ChunkMap.TrackedEntity> vanadium$skipFullScans(
            Int2ObjectMap<ChunkMap.TrackedEntity> instance) {
        if (Vanadium.config.enabled && Vanadium.config.parallelTracking) {
            return ObjectLists.emptyList();
        }
        return instance.values();
    }
}
