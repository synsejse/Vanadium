package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.runtime.CpuBudget;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * While the generation is held, a chunk of the End at negative coordinates is in the middle of its load. The server
 * thread asks for it without loading it, gets nothing at once, and another owner and the clock go on. Such a question
 * doesn't ask for a chunk that nobody generates, and runs none of the tasks that wait for the server thread. The level
 * doesn't claim to have the chunk either, so a height there is the bottom of the level, without a wait.
 *
 * <p>After the release the callbacks of the chunk's load find it before its load is complete. Nobody finds it any more
 * once its ticket is gone, and after the next load everybody finds the new one.
 */
final class NonLoadingChecks {
    /** Far from everybody, and from each other. */
    private static final ChunkPos LOADING = new ChunkPos(-650, -651);
    private static final ChunkPos IDLE = new ChunkPos(-650, -751);
    private static final ChunkPos ABSENT = new ChunkPos(-650, -851);

    /** Loads, and nothing else: no simulation, no end by itself and no place in the save. */
    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);
    private static final int FULL_RADIUS = 0;

    /** Of a ticket, as vanilla counts it from a full chunk. Vanilla itself generates no chunk that only has this. */
    private static final int IDLE_RADIUS =
            ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(ChunkStatus.TERRAIN);

    /** How many turns another owner has to get while the chunk is loading. */
    private static final int OTHER_TURNS = 3;

    private static final Duration LIMIT = Duration.ofSeconds(60);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);

    /** More than the steps take that run meanwhile. After it the held job fails, and with it the checks. */
    private static final long MAX_HOLD_SECONDS = 150;

    /** After it a height that waits for the held chunk releases it, well before the watchdog ends the server. */
    private static final long MAX_HEIGHT_SECONDS = 10;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turns. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_non_loading_checks", "release");

    private final MinecraftServer server;
    private final VanadiumServer vanadium;
    private final ServerLevel end;
    private final ServerChunkCache source;

    /** What vanilla has to do on the server thread for the chunks of the End. */
    private final Executor chunkTasks;

    private final CountDownLatch released = new CountDownLatch(1);
    private final List<CompletableFuture<Void>> held = new ArrayList<>();

    /** Whatever {@link #LOADING} was, in the order of its loads, from within their callbacks. */
    private final List<LevelChunk> loads = new ArrayList<>();
    private @Nullable LevelChunk unloaded;

    /** Whether the server thread has come to the task that {@link #checkMissing} left for it. */
    private boolean ranTask;

    /** An owner that has nothing to do with chunks. From {@link #admitOther} on. */
    private TurnHandle other;
    private final AtomicInteger otherTurns = new AtomicInteger();

    /** What vanilla tells other threads about {@link #LOADING} during the hold. From {@link #admitOther} on. */
    private CompletableFuture<Boolean> otherThreadHasChunk;
    private long slotBefore;
    private int tickBefore;

    NonLoadingChecks(MinecraftServer server) {
        this.server = server;
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the server has no End");
        this.source = this.end.getChunkSource();
        this.chunkTasks = Reflection.get(Reflection.field(ServerChunkCache.class, "mainThreadProcessor"), this.source);

        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, _) -> {
            if (level == this.end && chunk.getPos().equals(LOADING)) {
                this.checkOwnLoad(chunk);
            }
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            if (level == this.end && chunk.getPos().equals(LOADING)) {
                this.checkNotFound(LOADING);
                this.unloaded = chunk;
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.released.countDown());
    }

    void schedule(TickedChecks checks) {
        this.scheduleHold(checks);
        this.scheduleLoad(checks);
        this.scheduleReload(checks);

        checks.then("non-loading reads: remove the tickets", () -> {
            this.source.removeTicketWithRadius(TICKET, LOADING, FULL_RADIUS);
            this.source.removeTicketWithRadius(TICKET, IDLE, IDLE_RADIUS);
        });
        checks.await("non-loading reads: the chunks are gone", LIMIT, () ->
                this.holder(LOADING) == null && this.holder(IDLE) == null);
    }

    private void scheduleHold(TickedChecks checks) {
        checks.then("non-loading reads: hold the generation and ask for chunks", () -> {
            for (ChunkPos pos : List.of(LOADING, IDLE, ABSENT)) {
                check(this.holder(pos) == null, () -> "the chunk " + pos + " is there already");
            }
            // Jobs run in the order of their arrival, so those of the chunk come after these.
            int workers = CpuBudget.detect().backgroundWorkers();
            for (int i = 0; i < workers; i++) {
                this.held.add(this.vanadium.generation().run(Step.TERRAIN, this::awaitRelease, Runnable::run));
            }
            this.source.addTicketWithRadius(TICKET, LOADING, FULL_RADIUS);
            this.source.addTicketWithRadius(TICKET, IDLE, IDLE_RADIUS);
        });
        checks.await("non-loading reads: one chunk is in the middle of its load", LIMIT, () ->
                this.isLoading() && this.holder(IDLE) != null);

        checks.then("non-loading reads: admit another owner", this::admitOther);
        checks.await("non-loading reads: the others go on while the server thread asks", LIMIT, () -> {
            this.checkMissing();
            check(this.other.signal(), "the other owner has retired");
            return this.otherThreadHasChunk.isDone() && this.otherTurns.get() >= OTHER_TURNS
                    && this.vanadium.clock().slot() > this.slotBefore
                    && this.server.getTickCount() > this.tickBefore;
        });
    }

    private void scheduleLoad(TickedChecks checks) {
        checks.then("non-loading reads: ask for a height", this::checkMissingHeight);
        checks.then("non-loading reads: release the generation", () -> {
            check(this.otherThreadHasChunk.join(), "another thread got another answer than vanilla's");
            this.checkMissing();
            this.other.retire();
            this.released.countDown();
        });
        checks.await("non-loading reads: the chunk was found in its load and after it", GENERATION_LIMIT, () -> {
            // Throws what a held job threw.
            this.held.forEach(job -> job.getNow(null));
            return this.isFound(1);
        });
    }

    /** The next load is another chunk, from the file. */
    private void scheduleReload(TickedChecks checks) {
        checks.then("non-loading reads: let the chunk go", () ->
                this.source.removeTicketWithRadius(TICKET, LOADING, FULL_RADIUS));
        checks.await("non-loading reads: it is unloaded, and not found before that", LIMIT, () -> {
            ChunkHolder holder = this.holder(LOADING);
            if (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(ChunkStatus.FULL)) {
                this.checkNotFound(LOADING);
            }
            return holder == null && this.unloaded == this.loads.getFirst();
        });
        checks.then("non-loading reads: load it again", () -> {
            this.checkNotFound(LOADING);
            this.source.addTicketWithRadius(TICKET, LOADING, FULL_RADIUS);
        });
        checks.await("non-loading reads: the new chunk is found", GENERATION_LIMIT, () -> this.isFound(2));
        checks.then("non-loading reads: it is not the old one", () ->
                check(this.loads.getFirst() != this.loads.getLast(), "the unloaded chunk came back"));
    }

    /** On a worker. */
    private void awaitRelease() {
        try {
            check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held generation was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held generation was interrupted", e);
        }
    }

    private void admitOther() {
        this.slotBefore = this.vanadium.clock().slot();
        this.tickBefore = this.server.getTickCount();
        this.other = Objects.requireNonNull(this.vanadium.turns().admit(TurnPriority.ORDINARY, 0,
                (_, _) -> this.otherTurns.incrementAndGet()), "the pool has no place for another owner");
        this.otherThreadHasChunk = CompletableFuture.supplyAsync(
                () -> this.source.hasChunk(LOADING.x(), LOADING.z()), Util.backgroundExecutor());
    }

    private @Nullable ChunkHolder holder(ChunkPos pos) {
        return this.source.chunkMap.getUpdatingChunkIfPresent(pos.pack());
    }

    /** Vanilla has asked for the full chunk, and so far only its first step is there. */
    private boolean isLoading() {
        ChunkHolder holder = this.holder(LOADING);
        return holder != null && !holder.getFullChunkFuture().isDone()
                && holder.getChunkIfPresentUnchecked(ChunkStatus.EMPTY) != null;
    }

    /**
     * Vanilla would wait here for the chunk in the middle of its load. That ends only with the release, and then finds
     * the chunk.
     */
    private void checkMissing() {
        check(this.isLoading(), "the chunk is not in the middle of its load");
        this.ranTask = false;
        this.chunkTasks.execute(() -> this.ranTask = true);

        this.checkNotFound(LOADING);
        ChunkAccess first = Objects.requireNonNull(this.holder(LOADING)).getChunkIfPresentUnchecked(ChunkStatus.EMPTY);
        check(this.source.getChunk(LOADING.x(), LOADING.z(), ChunkStatus.EMPTY, false) == first,
                "a step that is there was not found");

        this.checkNotFound(IDLE);
        for (ChunkStatus status : ChunkStatus.getStatusList()) {
            check(this.source.getChunk(IDLE.x(), IDLE.z(), status, false) == null,
                    () -> "a chunk that nobody generates is at the step " + status);
        }
        check(Objects.requireNonNull(this.holder(IDLE)).getAllFutures().stream()
                .allMatch(step -> step.getSecond() == null), "a question has asked for a chunk");

        this.checkNotFound(ABSENT);
        check(this.holder(ABSENT) == null, "a question has added a chunk");
        check(!this.ranTask, "a question has run the server thread's tasks");
    }

    /**
     * Vanilla's height waits for a chunk that the level claims to have. If this one does, the release comes early, and
     * the check fails instead of the server.
     */
    private void checkMissingHeight() {
        this.checkMissing();
        CompletableFuture<Void> rescue = CompletableFuture.runAsync(this.released::countDown,
                CompletableFuture.delayedExecutor(MAX_HEIGHT_SECONDS, TimeUnit.SECONDS));
        int height;
        try {
            height = this.end.getHeight(Heightmap.Types.MOTION_BLOCKING, LOADING.getMinBlockX(),
                    LOADING.getMinBlockZ());
        } finally {
            rescue.cancel(false);
        }

        check(this.released.getCount() > 0, "a height has waited for the chunk");
        check(height == this.end.getMinY(), () -> "a chunk that is not there has the height " + height);
        this.checkMissing();
    }

    /** Also by the question that much of vanilla still asks, though it is deprecated. */
    @SuppressWarnings("deprecation")
    private void checkNotFound(ChunkPos pos) {
        check(this.source.getChunkNow(pos.x(), pos.z()) == null, () -> "getChunkNow has found " + pos);
        check(this.source.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == null,
                () -> "getChunk has found " + pos);
        check(this.end.getChunkForCollisions(pos.x(), pos.z()) == null, () -> "a collision has found " + pos);
        check(!this.source.hasChunk(pos.x(), pos.z()), () -> "hasChunk has found " + pos);
        check(!this.end.isLoaded(pos.getWorldPosition()), () -> "isLoaded has found " + pos);
        check(!this.end.hasChunkAt(pos.getWorldPosition()), () -> "hasChunkAt has found " + pos);
    }

    /** Also by the question that much of vanilla still asks, though it is deprecated. */
    @SuppressWarnings("deprecation")
    private void checkFound(LevelChunk chunk) {
        ChunkPos pos = chunk.getPos();
        check(this.source.getChunkNow(pos.x(), pos.z()) == chunk, "getChunkNow has not found the chunk");
        check(this.source.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == chunk,
                "getChunk has not found the chunk");
        check(this.end.getChunkForCollisions(pos.x(), pos.z()) == chunk, "a collision has not found the chunk");
        check(this.source.getChunk(pos.x(), pos.z(), ChunkStatus.EMPTY, false) instanceof ImposterProtoChunk imposter
                && imposter.getWrapped() == chunk, "an earlier step is not the full chunk's");
        check(this.source.hasChunk(pos.x(), pos.z()), "hasChunk has not found the chunk");
        check(this.end.isLoaded(pos.getWorldPosition()), "isLoaded has not found the chunk");
        check(this.end.hasChunkAt(pos.getWorldPosition()), "hasChunkAt has not found the chunk");
    }

    private void checkHeight(LevelChunk chunk) {
        ChunkPos pos = chunk.getPos();
        check(this.end.getHeight(Heightmap.Types.MOTION_BLOCKING, pos.getMinBlockX(), pos.getMinBlockZ())
                == chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, 0, 0) + 1, "the height is not the chunk's");
    }

    /** In a callback of the chunk's load. What fails here ends the server. */
    private void checkOwnLoad(LevelChunk chunk) {
        check(Objects.requireNonNull(this.holder(LOADING)).getChunkIfPresentUnchecked(ChunkStatus.FULL) == null,
                "the load was complete before its callback");
        this.checkFound(chunk);
        // As every read of a block or a height does. Last, because without the chunk it would wait for ever.
        check(this.source.getChunk(LOADING.x(), LOADING.z(), ChunkStatus.FULL, true) == chunk,
                "a callback that needs its chunk got another one");
        this.checkHeight(chunk);
        this.loads.add(chunk);
    }

    /** Whether the chunk's load with this number, from 1 on, is complete. Then it has to be found. */
    private boolean isFound(int load) {
        ChunkHolder holder = this.holder(LOADING);
        if (this.loads.size() < load || holder == null
                || holder.getChunkIfPresentUnchecked(ChunkStatus.FULL) == null) {
            return false;
        }

        check(this.loads.size() == load, "the chunk was loaded too often");
        this.checkFound(this.loads.getLast());
        this.checkHeight(this.loads.getLast());
        return true;
    }
}
