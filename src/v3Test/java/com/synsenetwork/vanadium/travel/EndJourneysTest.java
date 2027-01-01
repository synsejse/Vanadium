package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.travel.EndJourneys.Journey;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host, and strings stand for the travellers. */
final class EndJourneysTest {
    private static final String PIG = "pig";
    private static final String PLAYER = "player";

    private static final class Load implements ChunkLoad {
        private Future.State state = Future.State.RUNNING;
        private @Nullable RuntimeException failure;
        private boolean closed;

        @Override
        public Future.State state() {
            assertFalse(this.closed, "asked for chunks that are gone");
            if (this.failure != null) {
                throw this.failure;
            }
            return this.state;
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    private final List<Load> loads = new ArrayList<>();
    private final List<String> failures = new ArrayList<>();
    private final Set<String> gone = new HashSet<>();
    private final Set<String> frozen = new HashSet<>();
    private @Nullable RuntimeException lastCause;

    private final EndJourneys<String> journeys = new EndJourneys<>(_ -> {
        Load load = new Load();
        this.loads.add(load);
        return load;
    }, (traveller, arrival, cause) -> {
        assertFalse(((Load) arrival).closed, "the failed chunks are gone before anybody could look at them");
        this.failures.add(traveller);
        this.lastCause = cause;
    }, traveller -> !this.gone.contains(traveller), this.frozen::contains);

    @AfterEach
    void close() {
        this.journeys.close();
        this.journeys.close();
        assertTrue(this.loads.stream().allMatch(load -> load.closed), "chunks stay loaded");
        assertEquals(0, this.journeys.progress().waiting());
    }

    /** As in a tick of the traveller. */
    private boolean ask(String traveller) {
        return this.journeys.isReady(traveller, this.journeys.resume(traveller));
    }

    private void endTicks(int count) {
        for (int i = 0; i < count; i++) {
            this.journeys.endTick();
        }
    }

    @Test
    void aTravellerGoesOnceTheChunksAreThere() {
        assertFalse(this.ask(PIG));
        this.endTicks(1);
        assertFalse(this.ask(PIG));
        assertEquals(1, this.loads.size());

        this.loads.getFirst().state = Future.State.SUCCESS;
        assertTrue(this.ask(PIG));
        this.journeys.depart(PIG);
        this.journeys.depart(PIG);
        assertNull(this.journeys.get(PIG));
        assertFalse(this.loads.getFirst().closed, "the chunks are gone before the traveller's own tickets count");
        this.endTicks(1);
        assertTrue(this.loads.getFirst().closed);
        assertEquals(new EndProgress(0, 1, 0, 0), this.journeys.progress());
    }

    @Test
    void travellersDoNotWaitForEachOther() {
        assertFalse(this.ask(PIG));
        assertFalse(this.ask(PLAYER));
        this.loads.getLast().state = Future.State.SUCCESS;
        assertFalse(this.ask(PIG));
        assertTrue(this.ask(PLAYER));
    }

    @Test
    void whoDiesOrLeavesIsForgottenAtOnce() {
        assertFalse(this.ask(PIG));
        this.gone.add(PIG);
        this.endTicks(1);
        assertTrue(this.loads.getFirst().closed);
        assertEquals(new EndProgress(0, 0, 1, 0), this.journeys.progress());
    }

    @Test
    void whoDoesNotAskAnyMoreIsForgottenAfterAWhile() {
        assertFalse(this.ask(PIG));
        this.endTicks(EndJourneys.PATIENCE_TICKS + 1);
        assertNotNull(this.journeys.get(PIG));
        this.endTicks(1);
        assertNull(this.journeys.get(PIG));
        assertTrue(this.loads.getFirst().closed);
    }

    @Test
    void whoIsFrozenKeepsTheJourney() {
        assertFalse(this.ask(PIG));
        Journey journey = this.journeys.get(PIG);
        this.frozen.add(PIG);
        this.endTicks(EndJourneys.PATIENCE_TICKS * 2);
        assertSame(journey, this.journeys.resume(PIG));
    }

    @Test
    void whoIsDroppedAndComesBackBeginsAgain() {
        assertFalse(this.ask(PIG));
        Journey journey = this.journeys.get(PIG);
        this.journeys.drop(PIG);
        this.journeys.drop(PIG);
        assertNotSame(journey, this.journeys.resume(PIG));
        this.endTicks(1);
        assertTrue(this.loads.getFirst().closed);
        assertFalse(this.loads.getLast().closed);
        assertEquals(new EndProgress(1, 0, 1, 0), this.journeys.progress());
    }

    @Test
    void aFailureIsReportedOnceAndTriedAgainLater() {
        assertFalse(this.ask(PIG));
        this.loads.getFirst().state = Future.State.FAILED;
        for (int i = 0; i < EndJourneys.RETRY_TICKS; i++) {
            assertFalse(this.ask(PIG));
            this.endTicks(1);
        }
        assertEquals(List.of(PIG), this.failures);
        assertNull(this.lastCause);
        assertTrue(this.loads.getFirst().closed);
        assertEquals(1, this.loads.size());

        assertFalse(this.ask(PIG));
        assertEquals(2, this.loads.size());
        this.loads.getLast().state = Future.State.SUCCESS;
        assertTrue(this.ask(PIG));
        assertEquals(new EndProgress(1, 0, 0, 1), this.journeys.progress());
    }

    @Test
    void aSearchThatThrowsOnlyStopsItsOwnTraveller() {
        assertFalse(this.ask(PIG));
        assertFalse(this.ask(PLAYER));
        IllegalStateException failure = new IllegalStateException("no terrain");
        this.loads.getFirst().failure = failure;
        this.loads.getLast().state = Future.State.SUCCESS;
        assertFalse(this.ask(PIG));
        assertTrue(this.ask(PLAYER));
        assertEquals(List.of(PIG), this.failures);
        assertSame(failure, this.lastCause);
    }

    @Test
    void closingLetsGoOfEverything() {
        assertFalse(this.ask(PIG));
        assertFalse(this.ask(PLAYER));
        this.journeys.depart(PLAYER);
        this.journeys.close();
        assertTrue(this.loads.stream().allMatch(load -> load.closed));
    }
}
