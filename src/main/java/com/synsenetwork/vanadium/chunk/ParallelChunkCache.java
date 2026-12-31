package com.synsenetwork.vanadium.chunk;

import com.mojang.datafixers.DataFixer;
import com.synsenetwork.vanadium.diagnostics.ChunkMissEvent;
import com.synsenetwork.vanadium.diagnostics.ChunkWaitEvent;
import com.synsenetwork.vanadium.locate.AsyncLocate;
import com.synsenetwork.vanadium.tick.Attempt;
import com.synsenetwork.vanadium.tick.CurrentWave;
import com.synsenetwork.vanadium.tick.NotThere;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.entity.ChunkStatusUpdateListener;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.phys.AABB;
import org.jctools.maps.NonBlockingHashMapLong;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.function.Function;

/**
 * Finds loaded full chunks without a lock, on any thread. One that is missing ends the {@link Attempt} that needs it;
 * for anything else the server thread waits as in vanilla.
 */
public final class ParallelChunkCache extends ServerChunkCache {
    /** Around a full chunk that an {@link Attempt} lacks: what it reads next is mostly in a neighbour. */
    private static final int MISSED_RADIUS = 1;

    /** How often a search in the background asks for a chunk that is gone again before it has come. */
    private static final int SEARCH_REQUESTS = 3;

    private final Arrivals arrivals;
    private final AsyncLocate asyncLocate;

    /** Full chunks published by {@code LevelChunk.setLoaded}; removal matches the published instance. */
    private final NonBlockingHashMapLong<LevelChunk> loadedChunks = new NonBlockingHashMapLong<>();

    /**
     * Loaded chunks that C2ME has promoted to {@code BLOCK_TICKING} ({@code c2me$setBlockTicking(true)}). Served
     * lock-free to avoid C2ME's {@code NewChunkHolderVanillaInterface.getTickingChunk()} synchronizing on
     * {@code ItemHolder} and allocating a {@code ChunkResult} and a {@code CompletableFuture} on every call.
     */
    private final NonBlockingHashMapLong<LevelChunk> tickingChunks = new NonBlockingHashMapLong<>();
    private volatile boolean trackingTickingChunks;

    /**
     * Border proto-chunks (at {@code STRUCTURE_STARTS} or {@code STRUCTURE_REFERENCES}, outside {@link #loadedChunks})
     * that the active spawning wave has asked for. Cleared right after the wave, so that chunks are never retained
     * across unloads and 36 spawning workers do not contend on the same structure-origin C2ME {@code ItemHolder}.
     */
    private final NonBlockingHashMapLong<ChunkAccess> waveStructureChunks = new NonBlockingHashMapLong<>();
    private volatile boolean structureWaveActive;

    public ParallelChunkCache(ServerLevel level, LevelStorageSource.LevelStorageAccess storage, DataFixer dataFixer,
                              StructureTemplateManager structureManager, Executor workerExecutor,
                              ChunkGenerator generator, int viewDistance, int simulationDistance, boolean syncWrites,
                              ChunkStatusUpdateListener statusListener, Arrivals arrivals, AsyncLocate asyncLocate) {
        super(level, storage, dataFixer, structureManager, workerExecutor, generator, viewDistance, simulationDistance,
                syncWrites, statusListener);
        this.arrivals = arrivals;
        this.asyncLocate = asyncLocate;
    }

    @Override
    public @Nullable ChunkAccess getChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load) {
        Thread thread = Thread.currentThread();
        // A server "Main" worker thread must not load chunks off the main thread; bounce it back.
        if (isMinecraftMainWorker(thread)) {
            return CompletableFuture.supplyAsync(() -> this.getChunk(chunkX, chunkZ, status, load),
                    this.mainThreadProcessor).join();
        }

        long pos = ChunkPos.pack(chunkX, chunkZ);
        LevelChunk full = this.loadedChunks.get(pos);
        if (full != null) {
            return full;
        }
        if (thread instanceof AsyncLocate.SearchThread) {
            return this.getChunkForSearch(new ChunkPos(chunkX, chunkZ), status, load);
        }

        boolean inWave = CurrentWave.isInWave();
        boolean isStructure = inWave && this.structureWaveActive && isStructureStatus(status);
        if (isStructure) {
            ChunkAccess known = this.waveStructureChunk(pos, status);
            if (known != null) {
                return known;
            }
        }

        // Only a chunk the chunk system has already completed is used where it stands. Whoever can do without gets
        // nothing for one that is still loading; vanilla waits for it.
        ChunkHolder holder = this.getVisibleChunkIfPresent(pos);
        ChunkAccess chunk = holder == null ? null : this.completed(holder, status);
        if (chunk != null) {
            if (isStructure) {
                this.waveStructureChunks.putIfAbsent(pos, chunk);
            }
            return chunk;
        }
        if (!load) {
            return null;
        }
        if (Attempt.isRunning()) {
            throw this.notThere(new ChunkPos(chunkX, chunkZ), status);
        }
        if (inWave) {
            // Only the server thread can load it, and that waits for the wave to end.
            throw new IllegalStateException("part of a wave needs the chunk at " + chunkX + ", " + chunkZ + " ("
                    + status + "), which is not loaded, but is no attempt");
        }
        return this.awaitChunk(chunkX, chunkZ, status);
    }

    /** A full chunk without the shared four-entry vanilla cache, which is unsafe across threads. */
    @Override
    public @Nullable LevelChunk getChunkNow(int chunkX, int chunkZ) {
        return this.loadedChunks.get(ChunkPos.pack(chunkX, chunkZ));
    }

    /** For callers that already hold the packed position. */
    public @Nullable LevelChunk getChunkNow(long pos) {
        return this.loadedChunks.get(pos);
    }

    /**
     * Chunks that are still loading count, as in vanilla, but not while the levels tick: who asks reads a block there
     * next.
     */
    @Override
    public boolean hasChunk(int chunkX, int chunkZ) {
        if (this.getChunkNow(chunkX, chunkZ) != null) {
            return true;
        }
        return !CurrentWave.isInWave() && !Attempt.isInFrame() && super.hasChunk(chunkX, chunkZ);
    }

    /** Whether every chunk within a block of {@code box} is loaded. */
    public boolean isLoaded(AABB box) {
        int lastX = SectionPos.blockToSectionCoord(Mth.floor(box.maxX + 1));
        int lastZ = SectionPos.blockToSectionCoord(Mth.floor(box.maxZ + 1));
        for (int x = SectionPos.blockToSectionCoord(Mth.floor(box.minX - 1)); x <= lastX; x++) {
            for (int z = SectionPos.blockToSectionCoord(Mth.floor(box.minZ - 1)); z <= lastZ; z++) {
                if (this.getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Whether a chunk within a block of {@code box} is on its way. One that nothing loads does not count: it never
     * comes.
     */
    public boolean isLoading(AABB box) {
        int lastX = SectionPos.blockToSectionCoord(Mth.floor(box.maxX + 1));
        int lastZ = SectionPos.blockToSectionCoord(Mth.floor(box.maxZ + 1));
        for (int x = SectionPos.blockToSectionCoord(Mth.floor(box.minX - 1)); x <= lastX; x++) {
            for (int z = SectionPos.blockToSectionCoord(Mth.floor(box.minZ - 1)); z <= lastZ; z++) {
                if (this.getChunkNow(x, z) == null && super.hasChunk(x, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Packed positions of the published full chunks, for diagnostics and live checks. */
    public long[] loadedChunkPositions() {
        return this.loadedChunks.keySetLong();
    }

    /** Whether C2ME's {@code c2me$setBlockTicking} hook is feeding {@link #tickingChunks}. */
    public boolean isTrackingTickingChunks() {
        return this.trackingTickingChunks;
    }

    /** Lock-free {@code ChunkHolder.getTickingChunk()}, valid while {@link #isTrackingTickingChunks}. */
    public @Nullable LevelChunk getTickingChunkNow(long pos) {
        return this.tickingChunks.get(pos);
    }

    @Override
    public boolean isPositionTicking(long pos) {
        if (this.trackingTickingChunks) {
            return this.getLevel().shouldTickBlocksAt(pos) && this.tickingChunks.get(pos) != null;
        }
        return super.isPositionTicking(pos);
    }

    /** From {@code LevelChunk.setLoaded}, on whichever thread (the server's or C2ME's) changes the state. */
    public void setLoaded(LevelChunk chunk, boolean loaded) {
        long pos = chunk.getPos().pack();
        synchronized (this.loadedChunks) {
            if (loaded) {
                this.loadedChunks.put(pos, chunk);
                return;
            }

            if (this.loadedChunks.get(pos) == chunk) {
                this.loadedChunks.remove(pos);
            }
            if (this.tickingChunks.get(pos) == chunk) {
                this.tickingChunks.remove(pos);
            }
        }
    }

    /** From C2ME's {@code c2me$setBlockTicking}, when a chunk enters or leaves {@code BLOCK_TICKING}. */
    public void setBlockTicking(LevelChunk chunk, boolean ticking) {
        if (!this.trackingTickingChunks) {
            this.trackingTickingChunks = true;
        }

        long pos = chunk.getPos().pack();
        synchronized (this.loadedChunks) {
            if (ticking && this.loadedChunks.get(pos) == chunk) {
                this.tickingChunks.put(pos, chunk);
            } else if (!ticking && this.tickingChunks.get(pos) == chunk) {
                this.tickingChunks.remove(pos);
            }
        }
    }

    /** Enables the short-lived proto-chunk cache for structures; server thread, before {@code Stage.SPAWNING}. */
    public void beginStructureWave() {
        this.structureWaveActive = true;
    }

    /** Clears the proto-chunk cache for structures; server thread, right after {@code Stage.SPAWNING}. */
    public void endStructureWave() {
        this.structureWaveActive = false;
        if (!this.waveStructureChunks.isEmpty()) {
            this.waveStructureChunks.clear();
        }
    }

    /**
     * Whether a worker can get {@code status} at packed {@code pos} without the server thread: a published full chunk,
     * or a holder that has already reached {@code status}. Never blocks. Without a holder it returns false at once;
     * with one, {@link #completed} may start work toward {@code status} on that holder as a side effect (no holder is
     * ever created).
     */
    public boolean isAvailable(long pos, ChunkStatus status) {
        if (this.loadedChunks.containsKey(pos)) {
            return true;
        }

        boolean isStructure = this.structureWaveActive && isStructureStatus(status);
        if (isStructure && this.waveStructureChunk(pos, status) != null) {
            return true;
        }

        ChunkHolder holder = this.getVisibleChunkIfPresent(pos);
        ChunkAccess chunk = holder == null ? null : this.completed(holder, status);
        if (chunk == null) {
            return false;
        }

        if (isStructure) {
            this.waveStructureChunks.putIfAbsent(pos, chunk);
        }
        return true;
    }

    /**
     * Loads the chunk at packed {@code pos} up to {@code status} and keeps it for a while; does not wait. Server
     * thread.
     */
    public void loadForAWhile(long pos, ChunkStatus status) {
        this.addTicket(new Ticket(TicketType.PORTAL, ChunkLevel.byStatus(status)), ChunkPos.unpack(pos));
    }

    boolean isThere(ChunkPos center, ChunkArea area) {
        for (int x = center.x() - area.radius(); x <= center.x() + area.radius(); x++) {
            for (int z = center.z() - area.radius(); z <= center.z() + area.radius(); z++) {
                if (this.getChunk(x, z, area.status(), false) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Loads {@code area} around {@code center} with tickets of {@code type}. It fails when one of the chunks cannot be
     * loaded. The tickets outlive whoever needs the chunks now, so that the next to look finds them. Server thread.
     */
    CompletableFuture<?> load(ChunkPos center, ChunkArea area, TicketType type) {
        if (area.status() == ChunkStatus.FULL) {
            return this.addTicketAndLoadWithRadius(type, center, area.radius())
                    .thenAccept(result -> checkLoaded((ChunkResult<?>) result, center));
        }

        List<ChunkPos> positions = ChunkPos.rangeClosed(center, area.radius()).toList();
        for (ChunkPos pos : positions) {
            this.addTicket(new Ticket(type, ChunkLevel.byStatus(area.status())), pos);
        }
        return CompletableFuture.allOf(positions.stream()
                .map(pos -> this.getChunkFutureMainThread(pos.x(), pos.z(), area.status(), true)
                        .thenAccept(result -> checkLoaded(result, pos)))
                .toArray(CompletableFuture[]::new));
    }

    @Override
    public void close() throws IOException {
        try {
            super.close();
        } finally {
            this.endStructureWave();
            synchronized (this.loadedChunks) {
                this.loadedChunks.clear();
                this.tickingChunks.clear();
            }
        }
    }

    /** The chunk system reports a chunk that failed to load as one that was unloaded again. */
    private static void checkLoaded(ChunkResult<?> result, ChunkPos pos) {
        if (!result.isSuccess()) {
            throw new IllegalStateException("the chunk at " + pos + ", or one next to it, cannot be loaded: "
                    + result.getError());
        }
    }

    /** What ends the running {@link Attempt}. */
    private NotThere notThere(ChunkPos pos, ChunkStatus status) {
        ChunkMissEvent event = new ChunkMissEvent();
        if (event.shouldCommit()) {
            event.x = pos.x();
            event.z = pos.z();
            event.status = status.toString();
            event.commit();
        }

        ChunkArea area = new ChunkArea(status == ChunkStatus.FULL ? MISSED_RADIUS : 0, status);
        // For a tick the chunk only has to load: nothing in it ticks, and it goes again soon. A search needs all of its
        // chunks at once.
        TicketType type = this.arrivals.isSearching() ? TicketType.PORTAL : TicketType.PLAYER_SPAWN;
        return Attempt.end(() -> this.load(pos, area, type));
    }

    /** Vanilla's lookup: when the chunk is not there, the server does nothing but load it. */
    private @Nullable ChunkAccess awaitChunk(int chunkX, int chunkZ, ChunkStatus status) {
        ChunkWaitEvent event = new ChunkWaitEvent();
        event.begin();
        try {
            return super.getChunk(chunkX, chunkZ, status, true);
        } finally {
            event.end();
            if (event.shouldCommit()) {
                event.x = chunkX;
                event.z = chunkZ;
                event.status = status.toString();
                event.commit();
            }
        }
    }

    /**
     * For a search in the background: takes a chunk that is there, and otherwise has the server thread request it,
     * which is then free again. Only the search waits.
     *
     * <p>A full chunk needs a ticket that outlives a tick, or C2ME cancels its load. So does any chunk whose request
     * expired before the chunk was generated.
     */
    private @Nullable ChunkAccess getChunkForSearch(ChunkPos pos, ChunkStatus status, boolean load) {
        this.checkSearchAllowed();
        ChunkHolder holder = this.getVisibleChunkIfPresent(pos.pack());
        if (holder == null && !load) {
            return null;
        }

        ChunkAccess there = holder == null ? null : this.completed(holder, status);
        if (there != null) {
            return there;
        }

        for (int i = 0; i < SEARCH_REQUESTS; i++) {
            boolean keeps = load && (status == ChunkStatus.FULL || i > 0);
            CompletableFuture<ChunkResult<ChunkAccess>> request = CompletableFuture.supplyAsync(() -> {
                this.checkSearchAllowed();
                if (keeps) {
                    this.loadForAWhile(pos.pack(), status);
                }
                return this.getChunkFutureMainThread(pos.x(), pos.z(), status, load);
            }, this.mainThreadProcessor).thenCompose(Function.identity());

            ChunkAccess chunk = awaitForSearch(request, pos, status);
            if (chunk != null || !load || this.asyncLocate.isStopped()) {
                return chunk;
            }
        }
        return null;
    }

    private void checkSearchAllowed() {
        if (this.asyncLocate.isStopped()) {
            throw new CancellationException("the server is stopping");
        }
    }

    private static @Nullable ChunkAccess awaitForSearch(CompletableFuture<ChunkResult<ChunkAccess>> request,
                                                        ChunkPos pos, ChunkStatus status) {
        try {
            return unwrapped(request.get().orElse(null));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            CancellationException cancelled = new CancellationException("the search was interrupted");
            cancelled.initCause(e);
            throw cancelled;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof CancellationException cancelled) {
                throw cancelled;
            }

            throw new IllegalStateException("Async chunk load failed for (" + pos.x() + ", " + pos.z() + ") at "
                    + status, e.getCause());
        }
    }

    /**
     * C2ME's off-thread lookup: the chunk only if {@code holder} has already reached {@code status}, else null. Never
     * waits, but {@code scheduleChunkGenerationTask} can start work on {@code holder} for an incomplete status: vanilla
     * schedules {@code status} when the holder's ticket level allows it, and C2ME's holder triggers its deferred load.
     */
    private @Nullable ChunkAccess completed(ChunkHolder holder, ChunkStatus status) {
        return unwrapped(holder.scheduleChunkGenerationTask(status, this.chunkMap)
                .getNow(GenerationChunkHolder.UNLOADED_CHUNK).orElse(null));
    }

    private static @Nullable ChunkAccess unwrapped(@Nullable ChunkAccess chunk) {
        return chunk instanceof ImposterProtoChunk imposter ? imposter.getWrapped() : chunk;
    }

    /** What the active spawning wave has found at packed {@code pos}. */
    private @Nullable ChunkAccess waveStructureChunk(long pos, ChunkStatus status) {
        ChunkAccess chunk = this.waveStructureChunks.get(pos);
        return chunk != null && chunk.getPersistedStatus().isOrAfter(status) ? chunk : null;
    }

    private static boolean isStructureStatus(ChunkStatus status) {
        return status == ChunkStatus.STRUCTURE_STARTS || status == ChunkStatus.STRUCTURE_REFERENCES;
    }

    /** Minecraft owns this shared executor; only its identity is compared. */
    private static boolean isMinecraftMainWorker(Thread thread) {
        return thread instanceof ForkJoinWorkerThread worker && worker.getPool() == Util.backgroundExecutor().service();
    }
}
