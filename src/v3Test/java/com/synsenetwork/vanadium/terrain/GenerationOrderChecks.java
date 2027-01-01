package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Generates pairs of neighbouring chunks one chunk after the other, forwards or backwards, and writes down what comes
 * of them. The build compares two such worlds of the same seed.
 *
 * <p>A full chunk needs the features of all its neighbours, and vanilla always places those from the west to the east
 * and from the north to the south. So the order of full chunks wouldn't change which side of a border is decorated
 * first. Here each chunk is asked for its terrain and then for its features alone, after the one before it has them,
 * and only then for the rest. Nothing in the chunks ticks.
 */
final class GenerationOrderChecks {
    /** What is asked of all chunks before the next one of them. */
    private static final List<ChunkStatus> STEPS =
            List.of(ChunkStatus.TERRAIN, ChunkStatus.FEATURES, ChunkStatus.FULL);

    /** In chunks from the origin to the pairs on the borders between -1 and 0. */
    private static final int BORDER_DISTANCE = 400;

    /** In chunks from the origin, on both axes, to where the search for a structure begins. */
    private static final int STRUCTURE_DISTANCE = 1600;

    /** Two pairs at the borders and two in structures. */
    private static final int CHUNKS = 8;

    private static final Duration SEARCH_LIMIT = Duration.ofSeconds(120);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration STORAGE_LIMIT = Duration.ofSeconds(60);

    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    private final ServerLevel level;
    private final ServerChunkCache source;
    private final VanadiumServer vanadium;
    private final GenerationCapture capture;
    private final String order;
    private final boolean reversed;

    private @Nullable CompletableFuture<List<ChunkPos>> search;

    /** The same in both orders. */
    private final List<RemoteChunk> chunks = new ArrayList<>();

    /** The contents of each full chunk before it was unloaded. */
    private final List<List<String>> generated = new ArrayList<>();

    /** What the storage has been given until now is on the disk once this is done. */
    private @Nullable CompletableFuture<Void> written;

    /** @param order {@code forward} or {@code reversed} */
    GenerationOrderChecks(ServerLevel level, String order) {
        this.level = level;
        this.source = level.getChunkSource();
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        this.capture = new GenerationCapture(level);
        this.order = order;
        this.reversed = switch (order) {
            case "forward" -> false;
            case "reversed" -> true;
            default -> throw new IllegalArgumentException("vanadium.terrain.order is '" + order + "'");
        };
        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) ->
                this.chunks.forEach(remote -> remote.noteUnload(chunk)));
    }

    /** Also of chunks that have none left. */
    void removeTickets() {
        for (RemoteChunk chunk : this.chunks) {
            for (ChunkStatus step : STEPS) {
                this.source.removeTicketWithRadius(TICKET, chunk.pos(), ticketRadius(step));
            }
            chunk.removeTickets();
        }
    }

    void schedule(TickedChecks checks) {
        checks.then("order: look for structures across borders", this::startSearch);
        checks.await("order: the structures are found", SEARCH_LIMIT, this::haveFoundPlaces);

        this.scheduleInOrder(checks, ChunkStatus.TERRAIN);
        this.forEachChunk(checks, "order: write down the terrain and what was decided with it", index -> {
            ChunkAccess chunk = this.requireChunk(index, ChunkStatus.TERRAIN);
            this.capture.writeChunk(ChunkStatus.TERRAIN, chunk);
            this.capture.writeOres(chunk);
        });
        this.scheduleInOrder(checks, ChunkStatus.FEATURES);
        this.forEachChunk(checks, "order: write down the features", index -> this.capture.writeChunk(
                ChunkStatus.FEATURES, this.requireChunk(index, ChunkStatus.FEATURES)));
        this.scheduleInOrder(checks, ChunkStatus.FULL);
        this.forEachChunk(checks, "order: write down the full chunks", index -> {
            ChunkAccess chunk = this.chunks.get(index).requireFull();
            this.capture.writeChunk(ChunkStatus.FULL, chunk);
            this.generated.add(this.capture.contents(ChunkStatus.FULL, chunk));
        });

        this.scheduleReload(checks);
    }

    /** What was written down of the full chunks also comes back from the disk. */
    private void scheduleReload(TickedChecks checks) {
        this.scheduleUnload(checks, "order: save the chunks");
        checks.then("order: ask the storage to write", () ->
                this.written = this.source.chunkMap.synchronize(true));
        checks.await("order: the chunks are written", STORAGE_LIMIT, () -> {
            CompletableFuture<Void> writing = Objects.requireNonNull(this.written, "nobody asked for it");
            if (!writing.isDone()) {
                return false;
            }
            // Throws what the storage has thrown.
            writing.join();
            return true;
        });

        checks.then("order: ask for the chunks again", () -> this.chunks.forEach(RemoteChunk::askForFull));
        checks.await("order: the chunks are back", GENERATION_LIMIT, () -> {
            boolean areFull = true;
            for (RemoteChunk chunk : this.chunks) {
                areFull &= chunk.full() != null;
            }
            return areFull;
        });
        this.forEachChunk(checks, "order: loading changes nothing", this::checkReloaded);
        this.scheduleUnload(checks, "order: remove the chunks");
    }

    private void scheduleUnload(TickedChecks checks, String label) {
        checks.then(label + ", remove the tickets", this::removeTickets);
        checks.await(label + ", they are unloaded", STORAGE_LIMIT, () ->
                this.chunks.stream().allMatch(RemoteChunk::isUnloaded));
    }

    /** Asks for one chunk after the other, each once the one before it is there. */
    private void scheduleInOrder(TickedChecks checks, ChunkStatus step) {
        for (int i = 0; i < CHUNKS; i++) {
            int position = i;
            String label = "order: " + step.getName() + ", chunk " + (i + 1) + " of " + CHUNKS + " in this order";
            checks.then(label + ", ask for it", () -> this.ask(position, step));
            checks.await(label + ", it is there", GENERATION_LIMIT, () -> this.isFinished(position, step));
        }
    }

    /** One chunk per tick, so that no tick takes long. In the same order in both worlds. */
    private void forEachChunk(TickedChecks checks, String label, IntConsumer action) {
        for (int i = 0; i < CHUNKS; i++) {
            int index = i;
            checks.then(label + ", chunk " + (i + 1) + " of " + CHUNKS, () -> action.accept(index));
        }
    }

    /** On a thread of its own, so that the server goes on. */
    private void startSearch() {
        this.capture.begin(this.order);
        this.search = CompletableFuture.supplyAsync(() -> {
            StructureBorders borders = new StructureBorders(this.level);
            List<ChunkPos> places = new ArrayList<>(List.of(
                    new ChunkPos(-1, BORDER_DISTANCE), new ChunkPos(0, BORDER_DISTANCE),
                    new ChunkPos(-BORDER_DISTANCE, -1), new ChunkPos(-BORDER_DISTANCE, 0)));
            // Villages shape the ground around them. Mineshafts depend on the caves that they meet.
            places.addAll(borders.find(BuiltinStructureSets.VILLAGES, STRUCTURE_DISTANCE, -STRUCTURE_DISTANCE));
            places.addAll(borders.find(BuiltinStructureSets.MINESHAFTS, -STRUCTURE_DISTANCE, STRUCTURE_DISTANCE));
            return places;
        }, command -> Thread.ofPlatform().daemon().name("structure border search").start(command));
    }

    private boolean haveFoundPlaces() {
        CompletableFuture<List<ChunkPos>> running = Objects.requireNonNull(this.search, "nobody looks for places");
        if (!running.isDone()) {
            return false;
        }

        for (ChunkPos pos : running.join()) {
            this.chunks.add(new RemoteChunk(this.level, pos));
        }
        check(this.chunks.size() == CHUNKS, "there are " + this.chunks.size() + " places");
        return true;
    }

    /** @param position in the order of this run */
    private RemoteChunk inOrder(int position) {
        return this.chunks.get(this.reversed ? CHUNKS - 1 - position : position);
    }

    private void ask(int position, ChunkStatus step) {
        // Otherwise this chunk or a later one would have got there in an order that nobody asked for.
        for (int i = position; i < CHUNKS; i++) {
            RemoteChunk later = this.inOrder(i);
            check(!this.hasReached(later.pos(), step),
                    () -> later + " was at the step " + step.getName() + " before its turn");
        }

        RemoteChunk chunk = this.inOrder(position);
        if (step == ChunkStatus.FULL) {
            chunk.askForFull();
        } else {
            this.source.addTicketWithRadius(TICKET, chunk.pos(), ticketRadius(step));
        }
    }

    private boolean isFinished(int position, ChunkStatus step) {
        RemoteChunk chunk = this.inOrder(position);
        ChunkAccess finished = step == ChunkStatus.FULL ? chunk.full() : this.chunkAt(chunk.pos(), step);
        if (finished == null) {
            return false;
        }
        this.capture.noteFinished(step, chunk.pos());
        return true;
    }

    private boolean hasReached(ChunkPos pos, ChunkStatus step) {
        ChunkHolder holder = this.source.chunkMap.getUpdatingChunkIfPresent(pos.pack());
        ChunkStatus latest = holder == null ? null : holder.getLatestStatus();
        return latest != null && latest.isOrAfter(step);
    }

    /** As vanilla counts it from a full chunk. Negative for the steps before. */
    private static int ticketRadius(ChunkStatus step) {
        return ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(step);
    }

    /** Null as long as it isn't there. The first call after the ticket has taken effect asks vanilla to generate it. */
    private @Nullable ChunkAccess chunkAt(ChunkPos pos, ChunkStatus step) {
        ChunkHolder holder = this.source.chunkMap.getUpdatingChunkIfPresent(pos.pack());
        if (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(step)) {
            return null;
        }
        return holder.scheduleChunkGenerationTask(step, this.source.chunkMap)
                .getNow(GenerationChunkHolder.UNLOADED_CHUNK).orElse(null);
    }

    /** The chunk right after the step: a later one would have changes that don't belong to it. */
    private ChunkAccess requireChunk(int index, ChunkStatus step) {
        RemoteChunk remote = this.chunks.get(index);
        ChunkAccess chunk = this.chunkAt(remote.pos(), step);
        check(chunk != null, () -> remote + " is gone in spite of its ticket");
        check(chunk.getPersistedStatus() == step,
                () -> remote + " is at the step " + chunk.getPersistedStatus().getName());
        return chunk;
    }

    private void checkReloaded(int index) {
        RemoteChunk chunk = this.chunks.get(index);
        List<String> before = this.generated.get(index);
        List<String> after = this.capture.contents(ChunkStatus.FULL, chunk.requireFull());
        check(after.size() == before.size(), () -> chunk + " came back with other loot");
        for (int i = 0; i < before.size(); i++) {
            String expected = before.get(i);
            String actual = after.get(i);
            check(actual.equals(expected), () -> chunk + " came back with '" + actual + "' instead of '" + expected
                    + "'");
        }
    }

    /** At the end of the run: turns have generated all of it, and nothing is left in the running server. */
    void checkSettled() {
        for (Step step : Step.values()) {
            check(this.vanadium.generation().progress(step).finished() > 0, () -> "no turn has done " + step);
            check(this.vanadium.generation().progress(step).handedOver() == 0,
                    () -> "Minecraft's threads got a job of " + step);
        }
        for (RemoteChunk chunk : this.chunks) {
            check(!chunk.isPresent(), () -> chunk + " was loaded again");
        }
    }
}
