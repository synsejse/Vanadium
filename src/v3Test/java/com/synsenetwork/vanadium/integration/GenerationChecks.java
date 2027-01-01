package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.generation.GenerationTurns.Progress;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.runtime.CpuBudget;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * New terrain of the Nether and the End, far from everyone, comes from turns and is vanilla's. While all background
 * workers are held its jobs wait, and the server thread, the clock and another owner go on. Then the clock is frozen
 * with the jobs still waiting: they end all the same, and so do those that are asked for while it stands still.
 *
 * <p>Structure starts share the workers and come before the biomes. So the chunks that wait for the held workers get
 * theirs beforehand, or none of them would get as far as asking for its biomes.
 *
 * <p>The chunks stop after the terrain's step, before features of other chunks could change them. The tickets here
 * are not saved, and nothing in the Overworld changes. Other chunks may be generated meanwhile, so the counts are
 * only ever compared with a minimum.
 */
final class GenerationChecks {
    /** In each of the two dimensions, each time that chunks are asked for. */
    private static final int CHUNKS_PER_LEVEL = 2;

    /** The terrain of a chunk depends on its own biomes and those of its neighbours. */
    private static final int BIOMES_RADIUS = 1;
    private static final int BIOMES_PER_CHUNK = (2 * BIOMES_RADIUS + 1) * (2 * BIOMES_RADIUS + 1);

    /** Loads, and nothing else: no simulation, no end by itself and no place in the save. */
    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** Of the ticket, as vanilla counts it from a full chunk. Negative, because the terrain's step comes before. */
    private static final int TICKET_RADIUS =
            ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(ChunkStatus.TERRAIN);

    /** How many turns another owner has to get while the generation is held. */
    private static final int OTHER_TURNS = 3;

    private static final Duration TURN_LIMIT = Duration.ofSeconds(30);
    private static final Duration REQUEST_LIMIT = Duration.ofSeconds(60);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);

    /** More than the steps take that run meanwhile. After it the held job fails, and with it the checks. */
    private static final long MAX_HOLD_SECONDS = 150;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turns. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_generation_checks", "release");

    /** A chunk that nobody else needs. */
    private record FarChunk(NoiseReference reference, ChunkPos pos) {
        private ServerChunkCache source() {
            return this.reference.level().getChunkSource();
        }

        boolean isLoaded() {
            return this.source().chunkMap.getUpdatingChunkIfPresent(this.pos.pack()) != null;
        }

        void addTicket() {
            check(!this.isLoaded(), () -> this + " is there already");
            this.source().addTicketWithRadius(TICKET, this.pos, TICKET_RADIUS);
        }

        void removeTicket() {
            this.source().removeTicketWithRadius(TICKET, this.pos, TICKET_RADIUS);
        }

        /** Its terrain, or null as long as there is none. Also asks for it. */
        @Nullable ChunkAccess terrain() {
            return this.generate(this.pos, ChunkStatus.TERRAIN);
        }

        /**
         * Whether all chunks whose biomes the terrain needs have come to the step before those. Also asks for that.
         * The ticket reaches them and the chunks with the structures around them.
         */
        boolean isReadyForBiomes() {
            boolean isReady = true;
            for (ChunkPos near : this.biomeChunks()) {
                // All of them each time, because the first call for each is what asks for it.
                isReady &= this.generate(near, ChunkStatus.STRUCTURE_REFERENCES) != null;
            }
            return isReady;
        }

        /** Asks for nothing. Only once they have been {@linkplain #isReadyForBiomes ready}. */
        void checkNoBiomes() {
            for (ChunkPos near : this.biomeChunks()) {
                ChunkHolder holder = this.source().chunkMap.getUpdatingChunkIfPresent(near.pack());
                ChunkStatus status = holder == null ? null : holder.getLatestStatus();
                check(status == ChunkStatus.STRUCTURE_REFERENCES,
                        () -> near + ", which " + this + " needs, is at the step " + status);
            }
        }

        private List<ChunkPos> biomeChunks() {
            return ChunkPos.rangeClosed(this.pos, BIOMES_RADIUS).toList();
        }

        /**
         * A chunk at this step, or null as long as it hasn't got there. The first call after the tick that has seen the
         * ticket asks vanilla to generate it. Never waits.
         */
        private @Nullable ChunkAccess generate(ChunkPos chunk, ChunkStatus status) {
            ChunkHolder holder = this.source().chunkMap.getUpdatingChunkIfPresent(chunk.pack());
            if (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(status)) {
                return null;
            }

            return holder.scheduleChunkGenerationTask(status, this.source().chunkMap)
                    .getNow(GenerationChunkHolder.UNLOADED_CHUNK).orElse(null);
        }

        void checkTerrain(ChunkAccess chunk) {
            check(chunk.getPersistedStatus() == ChunkStatus.TERRAIN,
                    () -> this + " is at the step " + chunk.getPersistedStatus());
            this.reference.checkBiomes(chunk);
            this.reference.checkBlocks(chunk);
            if (this.reference.level().dimension() == Level.NETHER) {
                this.reference.checkBedrock(chunk);
            }
        }

        @Override
        public String toString() {
            return "the chunk " + this.pos + " of " + this.reference.level().dimension().identifier();
        }
    }

    private final MinecraftServer server;
    private final VanadiumServer vanadium;
    private final CountDownLatch released = new CountDownLatch(1);

    /** As many as there are background workers, so that no other job of the generation gets one. */
    private final int heldJobs = CpuBudget.detect().backgroundWorkers();

    /** Those jobs. A failure of theirs is only in here. */
    private final List<CompletableFuture<Void>> held = new ArrayList<>();

    /** Asked for while the clock runs, and while it is frozen. From {@link #findChunks} on. */
    private final List<FarChunk> early = new ArrayList<>();
    private final List<FarChunk> late = new ArrayList<>();

    /** How many chunks of the current list have been compared. */
    private int compared;

    /** From {@link #holdGeneration} on. */
    private Progress biomesBefore;
    private Progress terrainBefore;

    /** An owner that has nothing to do with chunks. From {@link #admitOther} on. */
    private TurnHandle other;
    private final AtomicInteger otherTurns = new AtomicInteger();

    /** When the current part began. */
    private long slotBefore;
    private int tickBefore;

    GenerationChecks(MinecraftServer server) {
        this.server = server;
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
    }

    /** Lets the held turns go on, also when the run has failed. Any number of times. */
    void release() {
        this.released.countDown();
    }

    void schedule(TickedChecks checks) {
        checks.then("generation: find places in the Nether and the End", this::findChunks);
        this.scheduleHold(checks);
        this.scheduleFreeze(checks);

        checks.then("generation: remove the tickets", () -> {
            this.early.forEach(FarChunk::removeTicket);
            this.late.forEach(FarChunk::removeTicket);
        });
        checks.await("generation: the chunks are unloaded", GENERATION_LIMIT, () ->
                this.early.stream().noneMatch(FarChunk::isLoaded) && this.late.stream().noneMatch(FarChunk::isLoaded));
    }

    /** Chunks wait for their biomes, and nobody waits for the chunks. */
    private void scheduleHold(TickedChecks checks) {
        checks.then("generation: ask for the structures of chunks", () -> this.early.forEach(FarChunk::addTicket));
        checks.await("generation: the chunks only need biomes and terrain", GENERATION_LIMIT, () -> {
            boolean areReady = true;
            for (FarChunk chunk : this.early) {
                areReady &= chunk.isReadyForBiomes();
            }
            return areReady;
        });

        checks.then("generation: hold it and ask for the terrain", () -> {
            this.early.forEach(FarChunk::checkNoBiomes);
            this.holdGeneration();
            this.checkNoneGenerated();
        });
        checks.await("generation: the jobs of the chunks wait", REQUEST_LIMIT, () -> {
            this.checkNoneGenerated();
            // Each has asked for all of its biomes at once.
            return this.generation().progress(Step.BIOMES).outstanding() >= this.early.size() * BIOMES_PER_CHUNK;
        });
        checks.then("generation: admit another owner", this::admitOther);
        checks.await("generation: the others go on while it is held", TURN_LIMIT, () -> {
            this.checkNoneGenerated();
            check(this.other.signal(), "the other owner has retired");
            return this.otherTurns.get() >= OTHER_TURNS && this.vanadium.clock().slot() > this.slotBefore
                    && this.server.getTickCount() > this.tickBefore;
        });
    }

    /** What the clock does is nothing to the generation. */
    private void scheduleFreeze(TickedChecks checks) {
        checks.then("generation: freeze the clock while the jobs wait", () -> {
            this.other.retire();
            check(!this.server.tickRateManager().isFrozen(), "the clock is frozen already");
            this.server.tickRateManager().setFrozen(true);
        });
        checks.await("generation: the clock is frozen", TURN_LIMIT, () -> this.vanadium.clock().isFrozen());
        checks.then("generation: release it", () -> {
            this.checkNoneGenerated();
            this.slotBefore = this.vanadium.clock().slot();
            this.release();
        });
        this.awaitTerrain(checks, "asked for before the freeze", this.early);
        checks.await("generation: turns have run the jobs from before the freeze", TURN_LIMIT, () ->
                this.haveFinished(this.early.size()));

        checks.then("generation: ask for chunks during the freeze", () -> this.late.forEach(FarChunk::addTicket));
        this.awaitTerrain(checks, "asked for during the freeze", this.late);
        checks.await("generation: turns have run the jobs from the freeze", TURN_LIMIT, () ->
                this.haveFinished(this.early.size() + this.late.size()));

        checks.then("generation: let the clock go on", () -> {
            this.checkFrozen();
            this.server.tickRateManager().setFrozen(false);
        });
        checks.await("generation: the clock goes on", TURN_LIMIT, () ->
                this.vanadium.clock().slot() > this.slotBefore);
    }

    private GenerationTurns generation() {
        return this.vanadium.generation();
    }

    private void findChunks() {
        for (ServerLevel level : List.of(this.level(Level.NETHER), this.level(Level.END))) {
            NoiseReference reference = new NoiseReference(level);
            List<ChunkPos> places = reference.findPlaces(2 * CHUNKS_PER_LEVEL);
            for (int i = 0; i < places.size(); i++) {
                (i < CHUNKS_PER_LEVEL ? this.early : this.late).add(new FarChunk(reference, places.get(i)));
            }
        }
    }

    private ServerLevel level(ResourceKey<Level> dimension) {
        return Objects.requireNonNull(this.server.getLevel(dimension), () -> "no level " + dimension.identifier());
    }

    /**
     * Jobs run in the order of their arrival. So what comes after these gets no turn until the release, no matter how
     * many lanes the generation has.
     */
    private void holdGeneration() {
        this.biomesBefore = this.generation().progress(Step.BIOMES);
        this.terrainBefore = this.generation().progress(Step.TERRAIN);
        for (int i = 0; i < this.heldJobs; i++) {
            // Handed over only once the server stops, which is after the release.
            this.held.add(this.generation().run(Step.TERRAIN, this::awaitRelease, Runnable::run));
        }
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
    }

    /** Neither the terrain nor any of the biomes that it needs. Also asks for the terrain. */
    private void checkNoneGenerated() {
        for (FarChunk chunk : this.early) {
            check(chunk.terrain() == null, () -> chunk + " was generated while all background workers were held");
            chunk.checkNoBiomes();
        }
    }

    /** Compares one chunk per tick, so that no tick takes long. */
    private void awaitTerrain(TickedChecks checks, String when, List<FarChunk> chunks) {
        checks.then("generation: compare the chunks " + when, () -> this.compared = 0);
        checks.await("generation: vanilla's terrain is in the chunks " + when, GENERATION_LIMIT, () -> {
            this.checkFrozen();
            // All of them each time, because that also asks for those that come later.
            List<@Nullable ChunkAccess> terrain = new ArrayList<>();
            for (FarChunk chunk : chunks) {
                terrain.add(chunk.terrain());
            }

            ChunkAccess next = terrain.get(this.compared);
            if (next == null) {
                return false;
            }
            chunks.get(this.compared).checkTerrain(next);
            this.compared++;
            return this.compared == chunks.size();
        });
    }

    /** Chunks that are generated don't let the simulation go on. */
    private void checkFrozen() {
        check(this.vanadium.clock().isFrozen() && this.vanadium.clock().slot() == this.slotBefore,
                "the clock went on during the freeze");
    }

    /** A chunk is there shortly before its last job counts as finished. */
    private boolean haveFinished(int chunks) {
        // Throws what a held job threw.
        this.held.forEach(job -> job.getNow(null));
        Progress biomes = this.generation().progress(Step.BIOMES);
        Progress terrain = this.generation().progress(Step.TERRAIN);
        check(biomes.handedOver() == this.biomesBefore.handedOver()
                && terrain.handedOver() == this.terrainBefore.handedOver(), "Minecraft's threads got a job");
        return biomes.finished() - this.biomesBefore.finished() >= chunks * BIOMES_PER_CHUNK
                && terrain.finished() - this.terrainBefore.finished() >= this.heldJobs + chunks;
    }
}
