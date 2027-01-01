package com.synsenetwork.vanadium.structure;

import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.generation.GenerationTurns.Progress;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.turn.TurnPool;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The starts are stand-ins and the test is the dispatcher. That Minecraft's own are the same is for the live run. */
@Timeout(60)
final class StartCreationTest {
    /** What the dispatcher would run next. */
    private final Queue<Runnable> dispatched = new ConcurrentLinkedQueue<>();

    /** In the order that it happened. */
    private final Queue<String> events = new ConcurrentLinkedQueue<>();
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    /** In a turn, or wherever the closed turns leave it to. */
    private CompletableFuture<String> create(GenerationTurns generation, String name, Runnable creation,
            Executor minecraft) {
        return this.step(name, generation.run(Step.STRUCTURES, () -> {
            creation.run();
            this.events.add(name + " created");
        }, minecraft));
    }

    private CompletableFuture<String> step(String name, CompletableFuture<Void> creation) {
        StartCreation running = new StartCreation(creation, this.dispatched::add);
        running.then(() -> this.events.add(name + " announced"));
        return running.finish(CompletableFuture.completedFuture(name));
    }

    private void dispatchNext() {
        await(() -> !this.dispatched.isEmpty(), "nothing came back to the dispatcher");
        this.dispatched.remove().run();
    }

    private TurnPool pool() {
        return new TurnPool(3, 64, 2, (_, thrown) -> this.failure.compareAndSet(null, thrown));
    }

    @Test
    void anotherChunkPassesAHeldStart() {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        try (TurnPool pool = this.pool(); GenerationTurns generation = new GenerationTurns(pool, 2)) {
            try {
                CompletableFuture<String> held = this.create(generation, "held", () -> {
                    entered.countDown();
                    await(gate, "the start was not released");
                }, this.dispatched::add);
                await(entered, "the held start did not begin");

                CompletableFuture<String> other = this.create(generation, "other", () -> { }, this.dispatched::add);
                this.dispatchNext();
                assertEquals("other", other.join());
                assertFalse(held.isDone());
                assertTrue(this.dispatched.isEmpty(), "the held chunk took the dispatcher");
                assertEquals(List.of("other created", "other announced"), List.copyOf(this.events));

                gate.countDown();
                this.dispatchNext();
                assertEquals("held", held.join());
            } finally {
                // The end of the pool waits for it.
                gate.countDown();
            }
        }
        assertEquals(List.of("other created", "other announced", "held created", "held announced"),
                List.copyOf(this.events));
        assertNull(this.failure.get());
    }

    /** The level must not hear of starts from a worker, nor the next step begin before it has. */
    @Test
    void theStepOnlyEndsOnTheDispatcher() {
        CompletableFuture<Void> creation = new CompletableFuture<>();
        CompletableFuture<String> step = this.step("chunk", creation);
        creation.complete(null);
        assertFalse(step.isDone());
        assertTrue(this.events.isEmpty(), "the level has heard of the starts from a worker");

        this.dispatchNext();
        assertEquals("chunk", step.join());
        assertTrue(this.dispatched.isEmpty());
    }

    @Test
    void aFailedStartFailsItsStepAndIsNotAnnounced() {
        IllegalStateException thrown = new IllegalStateException("no such template");
        CompletableFuture<String> step = this.step("chunk", CompletableFuture.failedFuture(thrown));

        assertSame(thrown, assertThrows(CompletionException.class, step::join).getCause());
        assertTrue(this.dispatched.isEmpty() && this.events.isEmpty());
    }

    @Test
    void aDispatcherThatRefusesFailsTheStep() {
        IllegalStateException refusal = new IllegalStateException("closed dispatcher");
        StartCreation running = new StartCreation(CompletableFuture.completedFuture(null), _ -> {
            throw refusal;
        });
        running.then(() -> this.events.add("announced"));

        CompletableFuture<String> step = running.finish(CompletableFuture.completedFuture("chunk"));
        assertSame(refusal, assertThrows(CompletionException.class, step::join).getCause());
        assertTrue(this.events.isEmpty());
    }

    @Test
    void aFailedAnnouncementFailsTheStep() {
        IllegalStateException thrown = new IllegalStateException("the level refuses the starts");
        StartCreation running = new StartCreation(CompletableFuture.completedFuture(null), this.dispatched::add);
        running.then(() -> {
            throw thrown;
        });
        CompletableFuture<String> step = running.finish(CompletableFuture.completedFuture("chunk"));

        this.dispatchNext();
        assertSame(thrown, assertThrows(CompletionException.class, step::join).getCause());
        assertTrue(this.dispatched.isEmpty());
    }

    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void aRefusedStartFailsItsStepAndIsNotAnnounced() {
        RejectedExecutionException refusal = new RejectedExecutionException("no more jobs");
        try (TurnPool pool = this.pool(); GenerationTurns generation = new GenerationTurns(pool, 2)) {
            generation.close();
            CompletableFuture<String> step = this.create(generation, "chunk", () -> { }, _ -> {
                throw refusal;
            });
            assertTrue(step.isDone(), "the step never ends");
            assertSame(refusal, assertThrows(CompletionException.class, step::join).getCause());
        }
        assertTrue(this.dispatched.isEmpty() && this.events.isEmpty());
        assertNull(this.failure.get());
    }

    /** As the server stops, Minecraft's background threads create the starts, and only the rest is the dispatcher's. */
    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void closedTurnsHandEachStartOverOnce() {
        Queue<Runnable> background = new ConcurrentLinkedQueue<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        IllegalStateException thrown = new IllegalStateException("no such template");
        try (TurnPool pool = new TurnPool(1, 64, 1, (_, failed) -> this.failure.compareAndSet(null, failed));
                GenerationTurns generation = new GenerationTurns(pool, 1)) {
            try {
                CompletableFuture<String> held = this.create(generation, "held", () -> {
                    entered.countDown();
                    await(gate, "the start was not released");
                }, background::add);
                await(entered, "the held start did not begin");
                CompletableFuture<String> waiting = this.create(generation, "waiting", () -> { }, background::add);
                CompletableFuture<String> broken = this.create(generation, "broken", () -> {
                    throw thrown;
                }, background::add);

                generation.close();
                generation.close();
                CompletableFuture<String> late = this.create(generation, "late", () -> { }, background::add);
                assertEquals(3, background.size(), "a start was lost or handed over twice");
                assertTrue(this.dispatched.isEmpty(), "the dispatcher got a start to create");

                background.forEach(Runnable::run);
                assertSame(thrown, assertThrows(CompletionException.class, broken::join).getCause());
                assertEquals(2, this.dispatched.size());
                assertFalse(waiting.isDone() || late.isDone());
                this.dispatchNext();
                this.dispatchNext();
                assertEquals("waiting", waiting.join());
                assertEquals("late", late.join());

                gate.countDown();
                this.dispatchNext();
                assertEquals("held", held.join());
            } finally {
                // The end of the pool waits for it.
                gate.countDown();
            }
            await(() -> generation.progress(Step.STRUCTURES).equals(new Progress(4, 1, 3, 0)),
                    "the starts were miscounted");
        }
        assertEquals(List.of("waiting created", "late created", "waiting announced", "late announced",
                "held created", "held announced"), List.copyOf(this.events));
        assertNull(this.failure.get());
    }
}
