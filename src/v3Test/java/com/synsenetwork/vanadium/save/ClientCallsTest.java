package com.synsenetwork.vanadium.save;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which calls of clients run and which are refused. The test's thread is the server's and
 * runs the queue when it likes.
 */
@Timeout(60)
final class ClientCallsTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final String REFUSED = "refused";

    private final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final ClientCalls calls = new ClientCalls(Thread.currentThread(), this.queue::add);

    /** What has run, in its order. Server thread. */
    private final List<String> ran = new ArrayList<>();

    private String run(String name) {
        this.ran.add(name);
        return name;
    }

    /** Hands the call in on a thread of its own, and returns once that is done. */
    private static <T> CompletableFuture<T> submit(ClientCalls calls, Supplier<T> method, Supplier<T> refusal) {
        CompletableFuture<CompletableFuture<T>> submitted = new CompletableFuture<>();
        Thread client = Thread.ofPlatform().daemon().start(() -> submitted.complete(calls.submit(method, refusal)));
        Threads.join(client, LIMIT);
        return submitted.join();
    }

    private CompletableFuture<String> submit(String name) {
        return submit(this.calls, () -> this.run(name), () -> REFUSED);
    }

    private void runQueue() {
        Runnable task = this.queue.poll();
        while (task != null) {
            task.run();
            task = this.queue.poll();
        }
    }

    private static <T> T result(CompletableFuture<T> call) {
        assertTrue(call.isDone(), "a client still waits");
        return call.join();
    }

    @Test
    void aCallWaitsForTheServerThread() {
        CompletableFuture<String> call = this.submit("first");
        assertFalse(call.isDone());
        assertEquals(List.of(), this.ran);

        this.runQueue();
        assertEquals("first", result(call));
        this.calls.close();
        assertEquals("first", result(call));
        assertEquals(List.of("first"), this.ran);
    }

    /** The server's queue can still get to it, because a server that stops runs tasks while it waits for chunks. */
    @Test
    void aRefusedCallNeverRuns() {
        CompletableFuture<String> call = this.submit("first");
        this.calls.close();
        assertEquals(REFUSED, result(call));
        assertEquals(1, this.queue.size());

        this.runQueue();
        assertEquals(List.of(), this.ran);
        assertEquals(REFUSED, result(call));
    }

    /** Even if the queue kept the task, it can't run or refuse it after the client has heard of the failure. */
    @Test
    void aQueueFailureEndsTheCallOnce() {
        IllegalStateException failure = new IllegalStateException("queue closed");
        try (ClientCalls calls = new ClientCalls(Thread.currentThread(), task -> {
            this.queue.add(task);
            throw failure;
        })) {
            CompletableFuture<String> call = submit(calls, () -> this.run("method"), () -> this.run("refusal"));
            assertSame(failure, assertThrows(ExecutionException.class, () -> call.get(0, TimeUnit.SECONDS)).getCause());
            this.runQueue();
        }
        assertTrue(this.ran.isEmpty());
    }

    @Test
    void aCallAfterTheCloseIsRefusedAtOnce() {
        this.calls.close();
        this.calls.close();
        assertEquals(REFUSED, result(this.submit("first")));
        assertTrue(this.queue.isEmpty(), "a refused call was kept");
        assertEquals(List.of(), this.ran);
    }

    /** The client has seen an open server and has not queued its call yet. */
    @Test
    void aCloseBeforeTheCallIsQueuedRefusesIt() {
        List<ClientCalls> closing = new ArrayList<>();
        ClientCalls calls = new ClientCalls(Thread.currentThread(), task -> {
            closing.getFirst().close();
            this.queue.add(task);
        });
        closing.add(calls);

        CompletableFuture<String> call = submit(calls, () -> this.run("first"), () -> REFUSED);
        assertEquals(REFUSED, result(call));
        this.runQueue();
        assertEquals(List.of(), this.ran);
    }

    @Test
    void everybodyInAFullQueueGetsAnAnswer() {
        List<CompletableFuture<String>> submitted = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            submitted.add(this.submit(Integer.toString(i)));
        }
        for (int i = 0; i < 10; i++) {
            this.queue.remove().run();
        }
        this.calls.close();
        for (int i = 0; i < submitted.size(); i++) {
            assertEquals(i < 10 ? Integer.toString(i) : REFUSED, result(submitted.get(i)));
        }

        this.runQueue();
        assertEquals(10, this.ran.size(), "a refused call has run");
    }

    /** As the server does, which waits for the threads of RCON's clients at its end. */
    @Test
    void theThreadOfAWaitingClientEnds() {
        Thread client = Thread.ofPlatform().daemon().start(
                () -> this.calls.submit(() -> this.run("first"), () -> REFUSED).join());
        Threads.await(() -> client.getState() == Thread.State.WAITING, "the client does not wait");
        this.calls.close();
        Threads.join(client, LIMIT);
        assertEquals(List.of(), this.ran);
    }

    /** Wherever the close falls, a call is run once or refused once. */
    @Test
    void callsDuringTheCloseAreRunOrRefused() {
        int clients = 4;
        int callsEach = 2000;
        AtomicIntegerArray runs = new AtomicIntegerArray(clients * callsEach);
        AtomicIntegerArray refusals = new AtomicIntegerArray(clients * callsEach);
        List<CompletableFuture<Void>> ends = new ArrayList<>();
        for (int i = 0; i < clients; i++) {
            int first = i * callsEach;
            CompletableFuture<Void> end = new CompletableFuture<>();
            ends.add(end);
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    for (int call = first; call < first + callsEach; call++) {
                        int index = call;
                        this.calls.submit(() -> runs.incrementAndGet(index), () -> refusals.incrementAndGet(index))
                                .get(LIMIT.toSeconds(), TimeUnit.SECONDS);
                    }
                    end.complete(null);
                } catch (Throwable t) {
                    end.completeExceptionally(t);
                }
            });
        }

        // So some have run by the close, and the clients are in the middle of it.
        Threads.await(() -> {
            Runnable task = this.queue.poll();
            if (task != null) {
                task.run();
            }
            return runs.get(callsEach / 4) == 1;
        }, "the clients don't get on");
        this.calls.close();
        Threads.await(() -> ends.stream().allMatch(CompletableFuture::isDone), "a client was forgotten");
        ends.forEach(CompletableFuture::join);

        this.runQueue();
        for (int i = 0; i < runs.length(); i++) {
            assertEquals(1, runs.get(i) + refusals.get(i), "a call was not answered exactly once");
        }
    }

    @Test
    void aCallThatHasBegunIsNotRefused() {
        CompletableFuture<String> call = submit(this.calls, () -> {
            this.calls.close();
            return this.run("first");
        }, () -> REFUSED);
        this.runQueue();
        assertEquals("first", result(call));
    }

    /** As Minecraft's own methods for it do. It would wait for itself otherwise. */
    @Test
    void theServerThreadNeverWaits() {
        assertEquals("first", result(this.calls.submit(() -> this.run("first"), () -> REFUSED)));
        this.calls.close();
        assertEquals("second", result(this.calls.submit(() -> this.run("second"), () -> REFUSED)));
        assertTrue(this.queue.isEmpty());

        IllegalStateException failure = new IllegalStateException("the test fails the call");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> this.calls.submit(() -> {
            throw failure;
        }, () -> REFUSED)));
    }

    @Test
    void failuresGoToTheClient() {
        IllegalStateException failure = new IllegalStateException("the test fails the call");
        IllegalStateException refusal = new IllegalStateException("the test refuses the call");
        Supplier<String> failing = () -> {
            throw failure;
        };
        Supplier<String> refusing = () -> {
            throw refusal;
        };

        CompletableFuture<String> failed = submit(this.calls, failing, refusing);
        this.runQueue();
        CompletableFuture<String> refused = submit(this.calls, failing, refusing);
        this.calls.close();
        CompletableFuture<String> late = submit(this.calls, failing, refusing);

        assertSame(failure, assertThrows(ExecutionException.class, () -> failed.get(0, TimeUnit.SECONDS)).getCause());
        assertSame(refusal, assertThrows(ExecutionException.class, () -> refused.get(0, TimeUnit.SECONDS)).getCause());
        assertSame(refusal, assertThrows(ExecutionException.class, () -> late.get(0, TimeUnit.SECONDS)).getCause());
    }
}
