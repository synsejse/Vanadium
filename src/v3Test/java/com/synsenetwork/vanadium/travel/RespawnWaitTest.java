package com.synsenetwork.vanadium.travel;

import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host, and strings stand for the settings. */
final class RespawnWaitTest {
    private static final Vec3 PLACE = new Vec3(-16.5, 64, -32.5);
    private static final Vec3 OTHER_PLACE = new Vec3(-20.5, 64, -32.5);
    private static final Vec3 ABOVE_PLACE = new Vec3(-16.5, 67, -32.5);
    private static final Vec3 HIGHER_PLACE = new Vec3(-16.5, 70, -32.5);

    private static final class Load implements ChunkLoad {
        private final String what;
        private Future.State state = Future.State.RUNNING;
        private boolean closed;

        private Load(String what) {
            this.what = what;
        }

        @Override
        public Future.State state() {
            return this.state;
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    private static final class Host implements RespawnHost<String> {
        private final List<Load> loads = new ArrayList<>();
        private final List<CompletableFuture<Vec3>> searches = new ArrayList<>();
        private String destination = "bed";
        private boolean hasBed = true;
        private boolean isFree = true;
        private @Nullable Vec3 lastResort;
        private int lastResorts;

        @Override
        public String destination() {
            return this.destination;
        }

        private Load load(String what) {
            Load load = new Load(what);
            this.loads.add(load);
            return load;
        }

        @Override
        public ChunkLoad loadSpawnPoint(String destination) {
            return this.load(destination);
        }

        @Override
        public boolean hasPlaceAtSpawnPoint(String destination) {
            assertEquals(Future.State.SUCCESS, this.open(destination).state, "looked before the chunks were there");
            return this.hasBed;
        }

        @Override
        public ChunkLoad loadWorldSpawn(String destination) {
            return this.load("world spawn");
        }

        @Override
        public CompletableFuture<Vec3> findWorldSpawn(String destination) {
            assertEquals(Future.State.SUCCESS, this.open("world spawn").state, "looked before the chunks were there");
            CompletableFuture<Vec3> search = new CompletableFuture<>();
            this.searches.add(search);
            return search;
        }

        @Override
        public ChunkLoad loadArrival(String destination, Vec3 place) {
            return this.load("arrival");
        }

        @Override
        public boolean isFree(String destination, Vec3 place) {
            assertEquals(Future.State.SUCCESS, this.open("arrival").state, "looked before the chunks were there");
            return this.isFree;
        }

        @Override
        public @Nullable Vec3 findLastResort(String destination, Vec3 place) {
            assertEquals(Future.State.SUCCESS, this.open("arrival").state, "looked before the chunks were there");
            this.lastResorts++;
            return this.lastResort;
        }

        /** The only one of these that is still held. */
        private Load open(String what) {
            List<Load> open = this.loads.stream().filter(load -> !load.closed && load.what.equals(what)).toList();
            assertEquals(1, open.size(), what);
            return open.getFirst();
        }
    }

    private final Host host = new Host();
    private final RespawnWait<String> wait = new RespawnWait<>(this.host);

    @AfterEach
    void close() {
        this.wait.close();
        assertTrue(this.host.loads.stream().allMatch(load -> load.closed), "chunks stay loaded");
        assertTrue(this.host.searches.stream().allMatch(CompletableFuture::isDone), "a search goes on");
    }

    private void expect(Future.State state, @Nullable Vec3 worldSpawnPlace) {
        assertEquals(state, this.wait.advance());
        assertEquals(worldSpawnPlace, this.wait.worldSpawnPlace());
    }

    private void finish(String load) {
        this.host.open(load).state = Future.State.SUCCESS;
    }

    /** Without a place at the bed, up to the search around the world's spawn. */
    private void beginSearch() {
        this.host.hasBed = false;
        this.expect(Future.State.RUNNING, null);
        this.finish("bed");
        this.expect(Future.State.RUNNING, null);
        this.finish("world spawn");
        this.expect(Future.State.RUNNING, null);
        assertEquals(1, this.host.searches.size());
    }

    @Test
    void aBedOnlyNeedsItsOwnChunks() {
        this.expect(Future.State.RUNNING, null);
        this.expect(Future.State.RUNNING, null);
        this.finish("bed");
        this.expect(Future.State.SUCCESS, null);
        this.expect(Future.State.SUCCESS, null);
        assertEquals(1, this.host.loads.size());
    }

    @Test
    void withoutABedThePlaceAroundTheWorldSpawnIsLoaded() {
        this.beginSearch();
        this.host.searches.getFirst().complete(PLACE);
        this.expect(Future.State.RUNNING, PLACE);
        this.finish("arrival");
        this.expect(Future.State.SUCCESS, PLACE);
        // Vanilla looks at the bed once more, and must find its chunk.
        this.host.open("bed");
    }

    @Test
    void aBedThatIsRemovedWhileThePlayerWaitsIsNotUsed() {
        this.expect(Future.State.RUNNING, null);
        this.finish("bed");
        this.expect(Future.State.SUCCESS, null);
        this.host.hasBed = false;
        this.expect(Future.State.RUNNING, null);
        this.host.open("world spawn");
    }

    @Test
    void aBedThatComesBackEndsTheWaitForTheSearch() {
        this.beginSearch();
        this.host.hasBed = true;
        this.expect(Future.State.SUCCESS, null);
    }

    @Test
    void anotherDestinationLetsGoOfTheOldOne() {
        this.beginSearch();
        this.host.destination = "anchor";
        this.host.hasBed = true;
        this.expect(Future.State.RUNNING, null);
        assertTrue(this.host.searches.getFirst().isCancelled());
        assertSame(this.host.open("anchor"), this.host.loads.getLast());
        assertEquals(1, this.host.loads.stream().filter(load -> !load.closed).count());

        this.finish("anchor");
        this.expect(Future.State.SUCCESS, null);
    }

    @Test
    void aPlaceThatIsBuiltOverIsLookedForAgain() {
        this.beginSearch();
        this.host.searches.getFirst().complete(PLACE);
        this.expect(Future.State.RUNNING, PLACE);
        this.finish("arrival");
        this.host.isFree = false;
        this.expect(Future.State.RUNNING, null);

        this.expect(Future.State.RUNNING, null);
        this.host.searches.getLast().complete(OTHER_PLACE);
        this.expect(Future.State.RUNNING, OTHER_PLACE);
        this.finish("arrival");
        this.host.isFree = true;
        this.expect(Future.State.SUCCESS, OTHER_PLACE);
    }

    /** Up to the last search, whose surroundings are not loaded yet. */
    private void buildOverEachPlace() {
        this.beginSearch();
        this.host.isFree = false;
        for (int i = 1; i < RespawnWait.MAX_SEARCHES; i++) {
            this.host.searches.getLast().complete(PLACE);
            this.expect(Future.State.RUNNING, PLACE);
            this.finish("arrival");
            this.expect(Future.State.RUNNING, null);
            this.expect(Future.State.RUNNING, null);
            assertEquals(i + 1, this.host.searches.size());
        }
        this.host.searches.getLast().complete(PLACE);
        this.expect(Future.State.RUNNING, PLACE);
        assertEquals(0, this.host.lastResorts, "a last resort before the last search is over");
    }

    @Test
    void theLastPlaceIsTakenAsItIsWhenItIsFree() {
        this.buildOverEachPlace();
        this.host.isFree = true;
        this.finish("arrival");
        this.expect(Future.State.SUCCESS, PLACE);
        assertEquals(0, this.host.lastResorts);
    }

    @Test
    void theLastPlaceIsLeftForTheLastResortWhenItIsBuiltOver() {
        this.buildOverEachPlace();
        this.host.lastResort = ABOVE_PLACE;
        this.finish("arrival");
        this.expect(Future.State.SUCCESS, ABOVE_PLACE);
        assertNull(this.wait.obstructedPlace());
        assertEquals(RespawnWait.MAX_SEARCHES, this.host.searches.size());
        this.host.open("arrival");
    }

    @Test
    void theLastResortIsLookedForAgainEachTime() {
        this.buildOverEachPlace();
        this.host.lastResort = ABOVE_PLACE;
        this.finish("arrival");
        this.expect(Future.State.SUCCESS, ABOVE_PLACE);
        this.host.lastResort = HIGHER_PLACE;
        this.expect(Future.State.SUCCESS, HIGHER_PLACE);
        this.host.isFree = true;
        this.expect(Future.State.SUCCESS, PLACE);
    }

    @Test
    void withoutALastResortTheRespawnFailsAndNamesThePlace() {
        this.buildOverEachPlace();
        this.finish("arrival");
        this.expect(Future.State.FAILED, null);
        assertEquals(PLACE, this.wait.obstructedPlace());
        assertNull(this.wait.searchFailure());
        assertEquals(RespawnWait.MAX_SEARCHES, this.host.searches.size());

        this.wait.close();
        assertNull(this.wait.obstructedPlace());
    }

    @Test
    void anotherDestinationGetsAllSearchesAgain() {
        this.buildOverEachPlace();
        this.host.destination = "anchor";
        this.expect(Future.State.RUNNING, null);
        this.finish("anchor");
        this.expect(Future.State.RUNNING, null);
        this.finish("world spawn");
        this.expect(Future.State.RUNNING, null);

        this.host.searches.getLast().complete(OTHER_PLACE);
        this.expect(Future.State.RUNNING, OTHER_PLACE);
        this.finish("arrival");
        this.expect(Future.State.RUNNING, null);
        assertEquals(0, this.host.lastResorts);
    }

    @Test
    void chunksThatCanNotBeLoadedAreAFailure() {
        this.expect(Future.State.RUNNING, null);
        this.host.open("bed").state = Future.State.FAILED;
        this.expect(Future.State.FAILED, null);
        assertNull(this.wait.searchFailure());
    }

    @Test
    void aSearchThatFailsSaysWhy() {
        this.beginSearch();
        IllegalStateException failure = new IllegalStateException("no terrain");
        this.host.searches.getFirst().completeExceptionally(failure);
        this.expect(Future.State.FAILED, null);
        assertSame(failure, this.wait.searchFailure());
    }

    @Test
    void closingEndsASearch() {
        this.beginSearch();
        this.wait.close();
        assertTrue(this.host.searches.getFirst().isCancelled());
        assertTrue(this.host.loads.stream().allMatch(load -> load.closed));
        this.wait.close();
    }
}
