package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.collections.ConcurrentIntObjectMap;
import com.synsenetwork.vanadium.collections.ConcurrentLongSet;
import com.synsenetwork.vanadium.spawning.SpawningPlayerSnapshot;
import com.synsenetwork.vanadium.tick.CurrentWave;
import com.synsenetwork.vanadium.tracking.EntityTracker;
import com.synsenetwork.vanadium.tracking.EntityTrackerAccess;
import com.synsenetwork.vanadium.tracking.TrackedAccess;
import com.synsenetwork.vanadium.tracking.TrackingStage;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.PlayerMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;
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

import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

/**
 * The level's entities, dirty chunks and tickets in concurrent collections, tracking by {@link EntityTracker} instead
 * of vanilla's trackers, lock-free lookups of ticking chunks for spawning, and autosaves in spare time.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin implements EntityTrackerAccess {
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
    private volatile Long2ObjectLinkedOpenHashMap<ChunkHolder> visibleChunkMap;

    @Shadow
    @Final
    private Long2LongMap nextChunkSaveTime;

    @Shadow
    private boolean saveChunkIfNeeded(ChunkHolder chunk, long now) {
        throw new AssertionError();
    }

    @Shadow
    public abstract DistanceManager getDistanceManager();

    @Shadow
    private void updateChunkTracking(ServerPlayer player) {
        throw new AssertionError();
    }

    @Unique
    private final ConcurrentLinkedQueue<ChunkPos> vanadium$dirtyChunks = new ConcurrentLinkedQueue<>();

    @Unique
    private EntityTracker vanadium$tracker;

    @Unique
    private double[] vanadium$spawnPlayerX = new double[16];

    @Unique
    private double[] vanadium$spawnPlayerZ = new double[16];

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.entityMap = new ConcurrentIntObjectMap<>();
        this.pendingGenerationTasks = new CopyOnWriteArrayList<>();
        this.toDrop = new ConcurrentLongSet();
        this.vanadium$tracker = new EntityTracker(this.level);
    }

    @Override
    public EntityTracker vanadium$tracker() {
        return this.vanadium$tracker;
    }

    @Inject(method = "setChunkUnsaved", at = @At("HEAD"), cancellable = true)
    private void vanadium$queueDirtyChunk(ChunkPos pos, CallbackInfo ci) {
        this.vanadium$dirtyChunks.add(pos);
        ci.cancel();
    }

    /** Only the server thread touches vanilla's ordered save set; workers never wait for saving. */
    @Inject(method = {"tick(Ljava/util/function/BooleanSupplier;)V", "saveChunksEagerly"}, at = @At("HEAD"))
    private void vanadium$collectDirtyChunks(BooleanSupplier haveTime, CallbackInfo ci) {
        ChunkPos pos;
        while ((pos = this.vanadium$dirtyChunks.poll()) != null) {
            this.chunksToEagerlySave.add(pos.pack());
        }
    }

    /**
     * Other entities come and go through concurrent maps and queues. A player changes tickets and views, which waves
     * rely on.
     */
    @Inject(method = {"addEntity", "removeEntity"}, at = @At("HEAD"))
    private void vanadium$refusePlayerInWave(Entity entity, CallbackInfo ci) {
        if (entity instanceof ServerPlayer && CurrentWave.isInWave()) {
            throw new IllegalStateException(entity + " joins or leaves its level during a wave");
        }
    }

    /**
     * Keeps vanilla's first loop; {@link TrackingStage} does the rest when the tick ends.
     */
    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void vanadium$updateChunkTracking(CallbackInfo ci) {
        for (ServerPlayer player : this.playerMap.getAllPlayers()) {
            this.updateChunkTracking(player);
        }
        ci.cancel();
    }

    @Redirect(method = "addEntity", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap$TrackedEntity;updatePlayers(Ljava/util/List;)V"))
    private void vanadium$startTracking(ChunkMap.TrackedEntity tracker, List<ServerPlayer> players) {
        this.vanadium$tracker.add(((TrackedAccess) tracker).vanadium$tracked());
    }

    @Redirect(method = "removeEntity", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap$TrackedEntity;broadcastRemoved()V"))
    private void vanadium$stopTracking(ChunkMap.TrackedEntity tracker) {
        this.vanadium$tracker.remove(((TrackedAccess) tracker).vanadium$tracked());
    }

    /**
     * Snapshots non-spectator player coordinates once and reads {@code BLOCK_TICKING} chunks directly from
     * {@link ParallelChunkCache}, skipping {@code visibleChunkMap.get} and per-chunk player-set iteration.
     */
    @WrapMethod(method = "collectSpawningChunks")
    private void vanadium$collectSpawningChunks(List<LevelChunk> output, Operation<Void> original) {
        if (Vanadium.config().fastPaths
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
            if (player.isSpectator()) {
                continue;
            }
            if (playerCount == xs.length) {
                int grown = xs.length * 2;
                xs = Arrays.copyOf(xs, grown);
                zs = Arrays.copyOf(zs, grown);
                this.vanadium$spawnPlayerX = xs;
                this.vanadium$spawnPlayerZ = zs;
            }
            xs[playerCount] = player.getX();
            zs[playerCount] = player.getZ();
            playerCount++;
        }
        if (playerCount == 0) {
            return;
        }

        LongIterator candidates = this.getDistanceManager().getSpawnCandidateChunks();
        while (candidates.hasNext()) {
            long packed = candidates.nextLong();
            LevelChunk chunk = cache.getTickingChunkNow(packed);
            if (chunk == null) {
                continue;
            }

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
            target = "Lnet/minecraft/server/level/ChunkHolder;getTickingChunk()"
                    + "Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk vanadium$fastTickingChunk(ChunkHolder holder) {
        if (this.level.getChunkSource() instanceof ParallelChunkCache cache && cache.isTrackingTickingChunks()) {
            return cache.getTickingChunkNow(holder.getPos().pack());
        }
        return holder.getTickingChunk();
    }

    /**
     * The scans over every tracker when a player joins, leaves or moves; the player's own job covers them each tick.
     */
    @Redirect(method = {"addEntity", "removeEntity", "move"}, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()"
                    + "Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<ChunkMap.TrackedEntity> vanadium$skipFullScans(
            Int2ObjectMap<ChunkMap.TrackedEntity> instance) {
        return ObjectLists.emptyList();
    }

    /**
     * One chunk at a time during an autosave, until {@code /save-off}; {@code visibleChunkMap} is a copy that never
     * changes.
     */
    @WrapMethod(method = "saveAllChunks")
    private void vanadium$saveInSpareTime(boolean flush, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (flush || vanadium == null || !vanadium.spareTime().isAutosaving()) {
            original.call(flush);
            return;
        }

        this.nextChunkSaveTime.clear();
        long now = Util.getMillis();
        Iterator<ChunkHolder> rest = this.visibleChunkMap.values().iterator();
        vanadium.spareTime().add(() -> {
            if (!rest.hasNext() || this.level.noSave) {
                return false;
            }

            this.saveChunkIfNeeded(rest.next(), now);
            return true;
        });
    }
}
