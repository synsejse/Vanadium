package com.synsenetwork.vanadium.travel;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host. It runs vanilla's callbacks as late as it wants to. */
final class SpawnSearchTest {
    private static final Vec3 PLACE = new Vec3(-16.5, 64, -32.5);

    private static final class Load implements CandidateLoad {
        private final CompletableFuture<Void> loaded = new CompletableFuture<>();
        private boolean isLeft;
        private boolean closed;

        @Override
        public CompletableFuture<?> loaded() {
            return this.loaded;
        }

        @Override
        public void leaveForTick() {
            assertFalse(this.closed, "the chunks may be gone already");
            this.isLeft = true;
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    /** One of vanilla's searches, with the callbacks that the server hasn't come to. */
    private static final class Finder {
        private final CompletableFuture<Vec3> finished = new CompletableFuture<>();
        private final SpawnSearch search = new SpawnSearch(this.finished);
        private final Queue<Runnable> server = new ArrayDeque<>();
        private final List<Load> looks = new ArrayList<>();

        /** Goes on to a place, whose callback does this after a look at the chunks. */
        private Load lookAt(Runnable then) {
            Load load = new Load();
            this.search.lookAt(load).whenCompleteAsync(this.search.unlessEnded((_, failure) -> {
                assertFalse(load.closed, "vanilla looks at chunks that may be gone");
                this.looks.add(load);
                if (failure == null) {
                    then.run();
                } else {
                    this.finished.completeExceptionally(failure);
                }
            }), this.server::add);
            return load;
        }

        private void runCallback() {
            this.server.remove().run();
        }
    }

    private final Finder finder = new Finder();

    @Test
    void theChunksStayUntilALateCallbackHasLooked() {
        Load load = this.finder.lookAt(() -> this.finder.finished.complete(PLACE));
        load.loaded.complete(null);
        assertFalse(load.closed);

        this.finder.runCallback();
        assertEquals(List.of(load), this.finder.looks);
        assertTrue(load.isLeft, "whoever wanted the place finds it unloaded");
        assertTrue(load.closed);
    }

    @Test
    void theNextPlaceIsAskedForBeforeTheLastOneGoes() {
        List<Load> next = new ArrayList<>();
        Load first = this.finder.lookAt(() -> next.add(this.finder.lookAt(() -> {
        })));
        first.loaded.complete(null);
        this.finder.runCallback();

        assertTrue(first.closed);
        assertFalse(first.isLeft);
        assertFalse(next.getFirst().closed);
        this.finder.finished.cancel(false);
        assertTrue(next.getFirst().closed);
    }

    @Test
    void cancellingLetsGoAtOnceWhileTheChunksLoad() {
        Load load = this.finder.lookAt(() -> this.finder.finished.complete(PLACE));
        this.finder.finished.cancel(false);
        assertTrue(load.closed);
        assertFalse(load.isLeft);

        // As when vanilla gives up on a chunk without a ticket.
        load.loaded.completeExceptionally(new IllegalStateException("unloaded"));
        this.finder.runCallback();
        assertTrue(this.finder.looks.isEmpty());
    }

    @Test
    void aCallbackThatWasOnItsWayDoesNotLookAfterACancellation() {
        Load load = this.finder.lookAt(() -> this.finder.finished.complete(PLACE));
        load.loaded.complete(null);
        this.finder.finished.cancel(false);
        assertTrue(load.closed);

        this.finder.runCallback();
        assertTrue(this.finder.looks.isEmpty());
    }

    @Test
    void chunksThatCanNotBeLoadedEndTheSearch() {
        Load load = this.finder.lookAt(() -> this.finder.finished.complete(PLACE));
        load.loaded.completeExceptionally(new IllegalStateException("no terrain"));
        assertFalse(load.closed);

        this.finder.runCallback();
        assertTrue(this.finder.finished.isCompletedExceptionally());
        assertTrue(load.closed);
        assertFalse(load.isLeft);
    }

    @Test
    void anotherSearchKeepsItsChunks() {
        Finder other = new Finder();
        Load load = this.finder.lookAt(() -> this.finder.finished.complete(PLACE));
        Load otherLoad = other.lookAt(() -> other.finished.complete(PLACE));
        otherLoad.loaded.complete(null);
        this.finder.finished.cancel(false);
        assertTrue(load.closed);
        assertFalse(otherLoad.closed);

        other.runCallback();
        assertEquals(List.of(otherLoad), other.looks);
    }

    @Test
    void onlyTheChunksNextToThePlaceAreLoaded() {
        assertEquals(List.of(new ChunkPos(-1, -1)), SpawnSearch.chunksAround(-8, -8));
        assertEquals(List.of(new ChunkPos(-1, 0), new ChunkPos(0, 0)), SpawnSearch.chunksAround(0, 8));
        assertEquals(List.of(new ChunkPos(-1, -1), new ChunkPos(-1, 0)), SpawnSearch.chunksAround(-2, -1));
        assertEquals(Set.of(new ChunkPos(-2, -2), new ChunkPos(-1, -2), new ChunkPos(-2, -1), new ChunkPos(-1, -1)),
                Set.copyOf(SpawnSearch.chunksAround(-16, -17)));
    }
}
