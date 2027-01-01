package com.synsenetwork.vanadium.tracking;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That a round leaves out the entities without changes, and no others. */
final class TrackingRoundsTest {
    private static final class Tracker implements RoundAccess {
        boolean isChanged;

        /** The rounds that needed no visit. */
        int passed;

        @Override
        public boolean vanadium$passUnchanged() {
            if (this.isChanged) {
                return false;
            }
            this.passed++;
            return true;
        }
    }

    private final TrackingRounds rounds = new TrackingRounds();
    private final ObjectArrayList<Tracker> trackers = new ObjectArrayList<>();

    private Tracker add(boolean isChanged) {
        Tracker tracker = new Tracker();
        tracker.isChanged = isChanged;
        this.trackers.add(tracker);
        return tracker;
    }

    /** As vanilla's loop, which sends what has changed. */
    private List<Tracker> visit() {
        List<Tracker> visited = new ArrayList<>();
        for (Tracker tracker : this.rounds.changed(this.trackers)) {
            visited.add(tracker);
            tracker.isChanged = false;
        }
        return visited;
    }

    @Test
    void visitsOnlyWhatHasChangedInItsOrder() {
        Tracker still = this.add(false);
        Tracker first = this.add(true);
        this.add(false);
        Tracker second = this.add(true);
        this.add(false);

        assertEquals(List.of(first, second), this.visit());
        assertEquals(new RoundProgress(5, 3), this.rounds.progress());

        assertEquals(List.of(), this.visit());
        assertEquals(new RoundProgress(10, 8), this.rounds.progress());
        assertEquals(2, still.passed);
        assertEquals(1, first.passed, "the round that visited it took note of the tick itself");

        still.isChanged = true;
        assertEquals(List.of(still), this.visit());
    }

    /** A visit can change those that follow, such as when a mod hears that somebody sees an entity. */
    @Test
    void visitsWhatAnEarlierVisitHasChanged() {
        this.add(true);
        Tracker later = this.add(false);

        ObjectIterator<Tracker> round = this.rounds.changed(this.trackers).iterator();
        round.next();
        later.isChanged = true;
        assertTrue(round.hasNext());
        assertEquals(later, round.next());
        assertFalse(round.hasNext());
    }

    @Test
    void asksOnceHoweverOftenTheLoopLooks() {
        this.add(false);
        Tracker changed = this.add(true);

        ObjectIterator<Tracker> round = this.rounds.changed(this.trackers).iterator();
        assertTrue(round.hasNext());
        assertTrue(round.hasNext());
        assertEquals(changed, round.next());
        assertFalse(round.hasNext());
        assertThrows(NoSuchElementException.class, round::next);
        assertEquals(new RoundProgress(2, 1), this.rounds.progress());
    }
}
