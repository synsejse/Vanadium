package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the server's. Time can end a round of visits early, so each waits until all had one. */
final class LocateRequestsTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final Pair<BlockPos, Holder<String>> FOUND = Pair.of(new BlockPos(1, 2, 3), Holder.direct("there"));

    /** A search and its sender, which note what they are asked to do. */
    private static final class Asked implements LocateSearch, LocateHost {
        final List<String> reports = new ArrayList<>();
        int visits;
        boolean isOver;
        boolean fails;
        boolean closed;
        boolean left;
        @Nullable String staleReason;
        @Nullable Pair<BlockPos, Holder<String>> found = FOUND;

        @Override
        public boolean advance() {
            assertFalse(this.closed, "a closed search was visited");
            this.visits++;
            if (this.fails) {
                throw new IllegalStateException("the search that is meant to fail");
            }
            return this.isOver;
        }

        @Override
        public @Nullable Pair<BlockPos, ? extends Holder<?>> found() {
            return this.found;
        }

        @Override
        public void close() {
            this.closed = true;
        }

        @Override
        public boolean hasLeft() {
            return this.left;
        }

        @Override
        public @Nullable String staleReason() {
            return this.staleReason;
        }

        @Override
        public void reportFound(Pair<BlockPos, ? extends Holder<?>> found) {
            assertEquals(FOUND, found);
            this.reports.add("found");
        }

        @Override
        public void reportMissing() {
            this.reports.add("missing");
        }

        @Override
        public void reportFailed() {
            this.reports.add("failed");
        }

        @Override
        public void reportCancelled(String reason) {
            this.reports.add("cancelled: " + reason);
        }
    }

    private final LocateRequests requests = new LocateRequests();

    private Asked submit() {
        Asked asked = new Asked();
        this.requests.submit(asked, () -> asked);
        return asked;
    }

    /** Each call gives one search a visit at least, and they take turns. */
    private void visitUntil(BooleanSupplier isDone) {
        for (int i = 0; i <= LocateRequests.MAX_REQUESTS; i++) {
            if (isDone.getAsBoolean()) {
                return;
            }
            this.requests.visitAll();
        }
        throw new AssertionError("a search had no visit");
    }

    @Test
    void searchesEndInAnyOrder() {
        Asked held = this.submit();
        Asked found = this.submit();
        Asked missing = this.submit();
        found.isOver = true;
        missing.isOver = true;
        missing.found = null;

        this.visitUntil(() -> this.requests.size() == 1);
        assertEquals(List.of("found"), found.reports);
        assertEquals(List.of("missing"), missing.reports);
        assertTrue(found.closed && missing.closed);
        assertTrue(held.reports.isEmpty() && !held.closed, "a search has ended that was not over");

        held.isOver = true;
        this.visitUntil(() -> this.requests.size() == 0);
        assertEquals(List.of("found"), held.reports);
        this.requests.visitAll();
        assertEquals(1, held.reports.size(), "a search was reported twice");
    }

    /** Also one that is over, whose answer would be about another world. */
    @Test
    void endsWhatNobodyCanUse() {
        Asked left = this.submit();
        Asked stale = this.submit();
        Asked other = this.submit();
        left.isOver = true;
        left.left = true;
        stale.isOver = true;
        stale.staleReason = "the world is another one";

        this.visitUntil(() -> this.requests.size() == 1 && other.visits > 0);
        assertTrue(left.closed && left.reports.isEmpty(), "a player who has left got an answer");
        assertTrue(stale.closed);
        assertEquals(List.of("cancelled: the world is another one"), stale.reports);
        assertEquals(0, left.visits + stale.visits, "a search went on that nobody can use");
        assertFalse(other.closed);
    }

    @Test
    void failureEndsOnlyItsOwnSearch() {
        Asked failing = this.submit();
        Asked other = this.submit();
        failing.fails = true;

        this.visitUntil(() -> this.requests.size() == 1 && other.visits > 0);
        assertEquals(List.of("failed"), failing.reports);
        assertTrue(failing.closed);
        assertFalse(other.closed);
    }

    @Test
    void refusesMoreThanTheLimit() {
        List<Asked> taken = new ArrayList<>();
        for (int i = 0; i < LocateRequests.MAX_REQUESTS; i++) {
            taken.add(this.submit());
        }
        Asked refused = new Asked();
        this.requests.submit(refused, () -> {
            throw new AssertionError("a search was begun without room for it");
        });
        assertEquals(List.of("cancelled: too many searches are already in progress"), refused.reports);
        assertEquals(LocateRequests.MAX_REQUESTS, this.requests.size());

        taken.getFirst().isOver = true;
        this.visitUntil(() -> taken.getFirst().closed);
        assertTrue(this.submit().reports.isEmpty(), "there is no room after a search has ended");
    }

    /** As with a full turn pool. */
    @Test
    void refusesSearchThatCannotBegin() {
        Asked refused = new Asked();
        this.requests.submit(refused, () -> null);
        assertEquals(List.of("cancelled: too many searches are already in progress"), refused.reports);
        assertEquals(0, this.requests.size());
    }

    @Test
    void closeEndsAll() {
        Asked waiting = this.submit();
        Asked left = this.submit();
        left.left = true;

        this.requests.close();
        this.requests.close();
        assertTrue(waiting.closed && left.closed);
        assertEquals(List.of("cancelled: the server is stopping"), waiting.reports);
        assertTrue(left.reports.isEmpty());
        assertEquals(0, this.requests.size());
    }
}
