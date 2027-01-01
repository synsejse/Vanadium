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

    private CompletableFuture<String> create(String name, Runnable creation, Executor workers) {
        StartCreation running = StartCreation.begin(() -> {
            creation.run();
            this.events.add(name + " created");
        }, workers, this.dispatched::add);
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
            Executor workers = generation.executor(Step.STRUCTURES, this.dispatched::add);
            try {
                CompletableFuture<String> held = this.create("held", () -> {
                    entered.countDown();
                    await(gate, "the start was not released");
                }, workers);
                await(entered, "the held start did not begin");

                CompletableFuture<String> other = this.create("other", () -> { }, workers);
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
        CompletableFuture<String> step = this.create("chunk", () -> { }, Runnable::run);
        assertFalse(step.isDone());
        assertEquals(List.of("chunk created"), List.copyOf(this.events));

        this.dispatchNext();
        assertEquals("chunk", step.join());
        assertTrue(this.dispatched.isEmpty());
    }

    @Test
    void aFailedStartFailsItsStepAndIsNotAnnounced() {
        IllegalStateException thrown = new IllegalStateException("no such template");
        CompletableFuture<String> step = this.create("chunk", () -> {
            throw thrown;
        }, Runnable::run);

        assertSame(thrown, assertThrows(CompletionException.class, step::join).getCause());
        assertTrue(this.dispatched.isEmpty() && this.events.isEmpty());
    }

    @Test
    void aDispatcherThatRefusesFailsTheStep() {
        IllegalStateException refusal = new IllegalStateException("closed dispatcher");
        StartCreation running = StartCreation.begin(() -> { }, Runnable::run, _ -> {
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
        StartCreation running = StartCreation.begin(() -> { }, Runnable::run, this.dispatched::add);
        running.then(() -> {
            throw thrown;
        });
        CompletableFuture<String> step = running.finish(CompletableFuture.completedFuture("chunk"));

        this.dispatchNext();
        assertSame(thrown, assertThrows(CompletionException.class, step::join).getCause());
        assertTrue(this.dispatched.isEmpty());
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
            Executor workers = generation.executor(Step.STRUCTURES, background::add);
            try {
                CompletableFuture<String> held = this.create("held", () -> {
                    entered.countDown();
                    await(gate, "the start was not released");
                }, workers);
                await(entered, "the held start did not begin");
                CompletableFuture<String> waiting = this.create("waiting", () -> { }, workers);
                CompletableFuture<String> broken = this.create("broken", () -> {
                    throw thrown;
                }, workers);

                generation.close();
                generation.close();
                CompletableFuture<String> late = this.create("late", () -> { }, workers);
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
            await(() -> generation.progress(Step.STRUCTURES).equals(new Progress(4, 1, 3)),
                    "the starts were miscounted");
        }
        assertEquals(List.of("waiting created", "late created", "waiting announced", "late announced",
                "held created", "held announced"), List.copyOf(this.events));
        assertNull(this.failure.get());
    }
}
