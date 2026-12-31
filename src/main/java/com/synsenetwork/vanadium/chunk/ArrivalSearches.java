package com.synsenetwork.vanadium.chunk;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.diagnostics.ArrivalEvent;
import com.synsenetwork.vanadium.tick.CurrentWave;
import com.synsenetwork.vanadium.tick.NotLoadedException;
import com.synsenetwork.vanadium.tick.SpareTimeQueue;
import com.synsenetwork.vanadium.tick.TickAttempt;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Finds the place where someone arrives ({@code asyncPortals}): behind a portal, or after death. Its chunks may not be
 * loaded, or not even exist. Vanilla reads the blocks there and waits for each missing chunk, and the whole server
 * waits with it. Here the search is a {@link TickAttempt} that starts over once the missing chunk has come, so only
 * who travels waits.
 *
 * <p>Server thread only, outside waves, except for {@link #isSearching} and {@link #beforeChange}. Searches take turns
 * in the server's spare time, so that many who arrive together do not make one long tick.
 */
public final class ArrivalSearches {
    /** Ends a search that only prepares: everything it needs is there. */
    private static final class Prepared extends RuntimeException {
        private Prepared() {
            super(null, null, false, false);
        }
    }

    /** Someone's search, step by step. */
    private final class Search<T> {
        private final Supplier<T> find;

        /** Null for one that only prepares. */
        private final @Nullable Consumer<T> arrive;
        private final Consumer<RuntimeException> fail;

        /** What the earlier steps lacked. */
        private final List<NotLoadedException> requests = new ArrayList<>();
        private final ArrivalEvent event = new ArrivalEvent();

        /** Chosen at random, so only once: a respawn looks for its place again when it happens. */
        private @Nullable CompletableFuture<Vec3> spawn;
        private @Nullable BlockPos spawnAround;

        /** Whether a missing chunk still ends the step that is running. */
        private boolean searching;

        private Search(Supplier<T> find, @Nullable Consumer<T> arrive, Consumer<RuntimeException> fail) {
            this.find = find;
            this.arrive = arrive;
            this.fail = fail;
            this.event.begin();
        }

        private void enqueue() {
            this.inSpareTime(this::step);
        }

        private void inSpareTime(Runnable work) {
            ArrivalSearches.this.spareTime.addUrgent(() -> {
                try {
                    work.run();
                } catch (RuntimeException e) {
                    this.fail.accept(e);
                }
                return false;
            });
        }

        private void step() {
            this.event.attempts++;
            NotLoadedException missing = this.attempt();
            if (missing == null) {
                this.event.isPreparation = this.arrive == null;
                this.event.commit();
                return;
            }

            // All of them again: the first chunk must not be gone before the last has come.
            for (NotLoadedException earlier : this.requests) {
                earlier.request().get();
            }
            this.requests.add(missing);
            ArrivalSearches.this.load(missing, failure -> {
                if (failure == null) {
                    this.enqueue();
                } else {
                    this.inSpareTime(() -> {
                        throw new CompletionException(failure);
                    });
                }
            });
        }

        /** What was missing, or null when the search is over. */
        private @Nullable NotLoadedException attempt() {
            Search<?> outer = ArrivalSearches.this.current;
            ArrivalSearches.this.current = this;
            this.searching = true;
            try {
                return TickAttempt.run(Search::findAndArrive, this);
            } catch (Prepared _) {
                return null;
            } finally {
                this.searching = false;
                ArrivalSearches.this.current = outer;
            }
        }

        private void findAndArrive() {
            T place = this.find.get();
            if (this.searching) {
                this.commit();
            }
            if (this.arrive != null) {
                this.arrive.accept(place);
            }
        }

        private void commit() {
            TickAttempt.commit();
            this.searching = false;
        }

        private @Nullable BlockPos spawnPlace(ServerLevel level, BlockPos around) {
            if (this.searching && !around.equals(this.spawnAround)) {
                this.spawnAround = around;
                this.spawn = PlayerSpawnFinder.findSpawn(level, around);
            }

            CompletableFuture<Vec3> place = this.spawn;
            if (place == null) {
                return null;
            }
            if (place.isDone()) {
                return BlockPos.containing(place.join());
            }
            if (this.searching) {
                throw TickAttempt.end(() -> place);
            }
            return null;
        }
    }

    private final MinecraftServer server;
    private final SpareTimeQueue spareTime;

    /** The search whose step is running. */
    private @Nullable Search<?> current;

    public ArrivalSearches(MinecraftServer server, SpareTimeQueue spareTime) {
        this.server = server;
        this.spareTime = spareTime;
    }

    /** Whether the running {@link TickAttempt} is a search. Any thread. */
    public boolean isSearching() {
        Search<?> search = this.ownSearch();
        return search != null && search.searching;
    }

    /**
     * Calls {@code find} until everything it needs is there, then {@code arrive} with what it returned. {@code fail}
     * gets what either throws, or why a chunk cannot be loaded.
     */
    public <T> void search(Supplier<T> find, Consumer<T> arrive, Consumer<RuntimeException> fail) {
        if (isEnabled()) {
            new Search<>(find, arrive, fail).enqueue();
            return;
        }

        try {
            arrive.accept(find.get());
        } catch (RuntimeException e) {
            fail.accept(e);
        }
    }

    /**
     * Loads what {@code find} needs, for a {@link #search} that will probably follow. It ends before it would change a
     * block, and when something fails, which is for the search to report.
     */
    public void prepare(Supplier<?> find) {
        if (isEnabled()) {
            new Search<>(find, null, _ -> {
            }).enqueue();
        }
    }

    /**
     * A search that changes something must not start over: from here on it waits for chunks as vanilla does. Any
     * thread.
     */
    public void beforeChange() {
        Search<?> search = this.ownSearch();
        if (search == null || !search.searching) {
            return;
        }
        if (search.arrive == null) {
            throw new Prepared();
        }

        search.commit();
    }

    /**
     * Ends the running search unless all of {@code areas} around {@code center} are there. What is missing is loaded at
     * the same time.
     */
    public void require(ServerLevel level, ChunkPos center, ChunkArea... areas) {
        if (!this.isSearching()) {
            return;
        }

        LoadedChunkCache chunks = (LoadedChunkCache) level.getChunkSource();
        if (Stream.of(areas).allMatch(area -> chunks.isThere(center, area))) {
            return;
        }

        throw TickAttempt.end(() -> CompletableFuture.allOf(Stream.of(areas)
                .map(area -> chunks.load(center, area, TicketType.PORTAL)).toArray(CompletableFuture[]::new)));
    }

    /** From any thread: runs {@code then} on the server thread once what is {@code missing} has come, if it does. */
    public void whenLoaded(NotLoadedException missing, Runnable then) {
        CurrentWave.runAfterParallelWave(() -> this.load(missing, failure -> {
            if (failure == null) {
                then.run();
            }
        }));
    }

    /**
     * Asks for what is {@code missing} and calls {@code then} on the server thread once it has come, or with the reason
     * why it never will.
     */
    private void load(NotLoadedException missing, Consumer<@Nullable Throwable> then) {
        missing.request().get().whenComplete((_, failure) ->
                this.server.schedule(this.server.wrapRunnable(() -> then.accept(failure))));
    }

    /**
     * The running search's place for a player without a bed near {@code around}; null if vanilla has to find one now.
     */
    public @Nullable BlockPos spawnPlace(ServerLevel level, BlockPos around) {
        return this.current == null ? null : this.current.spawnPlace(level, around);
    }

    /**
     * The search whose step the calling thread runs, or null. Others ask while the server thread searches, too: an
     * integrated server's client changes the blocks of its own level.
     */
    private @Nullable Search<?> ownSearch() {
        Search<?> search = this.current;
        return search != null && this.server.isSameThread() ? search : null;
    }

    private static boolean isEnabled() {
        return Vanadium.config().enabled && Vanadium.config().asyncPortals;
    }
}
