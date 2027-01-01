package com.synsenetwork.vanadium.structure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Searches end when a test says so. That Minecraft's steps wait for them is for the live suite. */
@Timeout(60)
final class RingPositionsTest {
    private final CompletableFuture<List<Integer>> first = new CompletableFuture<>();
    private final CompletableFuture<List<Integer>> second = new CompletableFuture<>();
    private final RingPositions positions = new RingPositions(List.of(this.first, this.second));

    /** What the worldgen thread would run next. */
    private final Queue<Runnable> resumed = new ArrayDeque<>();
    private int steps;

    private CompletableFuture<Integer> ask(Supplier<CompletableFuture<Integer>> answer) {
        return this.positions.whenKnown(this.resumed::add, () -> {
            this.steps++;
            return answer.get();
        });
    }

    @Test
    void aStepWaitsForEverySearchAndThenRunsWhereItIsResumed() {
        CompletableFuture<Integer> asked = this.ask(() -> CompletableFuture.completedFuture(this.first.join().size()));
        this.first.complete(List.of(1, 2, 3));
        assertFalse(this.positions.areKnown());
        assertTrue(this.resumed.isEmpty(), "resumed before the last search has ended");

        this.second.complete(List.of());
        assertTrue(this.positions.areKnown());
        assertEquals(0, this.steps, "the step ran on the thread of a search");

        this.resumed.remove().run();
        assertEquals(1, this.steps);
        assertEquals(3, asked.join());
        assertTrue(this.resumed.isEmpty(), "resumed twice");
    }

    @Test
    void aStepRunsAtOnceWhenThePositionsAreKnown() {
        this.first.complete(List.of());
        this.second.complete(List.of());
        CompletableFuture<Integer> result = new CompletableFuture<>();
        assertSame(result, this.ask(() -> result));
        assertEquals(1, this.steps);
        assertTrue(this.resumed.isEmpty());
    }

    @Test
    void aLevelWithoutRingsNeverWaits() {
        assertTrue(new RingPositions(List.of()).areKnown());
    }

    @Test
    void aDispatcherThatRefusesAStepFailsItWithoutRunningIt() {
        IllegalStateException failure = new IllegalStateException("closed dispatcher");
        CompletableFuture<Integer> asked = this.positions.whenKnown(_ -> {
            throw failure;
        }, () -> CompletableFuture.completedFuture(++this.steps));
        this.first.complete(List.of());
        this.second.complete(List.of());

        assertSame(failure, assertThrows(CompletionException.class, asked::join).getCause());
        assertEquals(0, this.steps);
    }

    /** What the step begins may take longer than the step. */
    @Test
    void aResumedStepEndsWithWhatItReturns() {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        CompletableFuture<Integer> asked = this.ask(() -> result);
        this.first.complete(List.of());
        this.second.complete(List.of());
        this.resumed.remove().run();
        assertFalse(asked.isDone());

        result.complete(7);
        assertEquals(7, asked.join());
    }

    /** As Minecraft's own join would, and only once the other search has ended, too. */
    @Test
    void aFailedSearchFailsInTheStepThatAsksForIt() {
        CompletableFuture<Integer> asked = this.ask(() -> CompletableFuture.completedFuture(this.first.join().size()));
        IllegalStateException failure = new IllegalStateException("no biome");
        this.first.completeExceptionally(failure);
        assertFalse(this.positions.areKnown());

        this.second.complete(List.of());
        assertTrue(this.positions.areKnown());
        this.resumed.remove().run();
        assertEquals(1, this.steps);
        assertSame(failure, assertThrows(CompletionException.class, asked::join).getCause());
    }
}
