package com.synsenetwork.vanadium.live;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Threads of a test's own that use one thing at the same time, and how they wait for each other. */
public final class Threads {
    /** How long {@link #await} waits. */
    private static final long WAIT_SECONDS = 10;

    /** What each of them does. */
    @FunctionalInterface
    public interface Body {
        /** @param index the thread's number, from 0 on */
        void run(int index) throws Exception;
    }

    private Threads() {
    }

    /** Runs the body on so many threads, which begin together. Fails if one of them does, or takes longer than this. */
    public static void runTogether(int threads, Duration limit, Body body) {
        CountDownLatch start = new CountDownLatch(threads);
        List<Future<?>> running = new ArrayList<>();
        long deadline = System.nanoTime() + limit.toNanos();
        ExecutorService pool = Executors.newFixedThreadPool(threads, Thread.ofPlatform().daemon().factory());
        try {
            for (int i = 0; i < threads; i++) {
                int index = i;
                running.add(pool.submit(() -> {
                    start.countDown();
                    start.await();
                    body.run(index);
                    return null;
                }));
            }
            for (Future<?> thread : running) {
                thread.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            }
        } catch (ExecutionException e) {
            throw new AssertionError("a thread failed", e.getCause());
        } catch (InterruptedException | TimeoutException e) {
            throw new AssertionError("a thread did not finish", e);
        } finally {
            pool.shutdownNow();
        }
    }

    /** Waits for the other threads that meet at the barrier. */
    public static void await(CyclicBarrier barrier) {
        try {
            barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
            throw new AssertionError("not all threads came to the barrier", e);
        }
    }

    /** Waits until another thread has opened the gate. */
    public static void await(CountDownLatch gate) {
        await(gate, "a gate stayed closed");
    }

    /** {@link #await(CountDownLatch)} with a message that says what the other one did not do. */
    public static void await(CountDownLatch gate, String failure) {
        await(gate, () -> failure);
    }

    /** For a message that only makes sense once it fails. */
    public static void await(CountDownLatch gate, Supplier<String> failure) {
        try {
            Checks.check(gate.await(WAIT_SECONDS, TimeUnit.SECONDS), failure);
        } catch (InterruptedException e) {
            throw new AssertionError(failure.get(), e);
        }
    }

    /** Waits until the condition holds. Asks all the time, because what waits for it may be a tick. */
    public static void await(BooleanSupplier condition, String failure) {
        await(condition, () -> failure);
    }

    /** For a message that only makes sense once it fails. */
    public static void await(BooleanSupplier condition, Supplier<String> failure) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!condition.getAsBoolean()) {
            Checks.check(System.nanoTime() < deadline, failure);
            Thread.onSpinWait();
        }
    }

    /** Is busy for so long, as real work would be. */
    public static void spin(long nanos) {
        long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    public static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Waits until the thread has ended, and fails if that takes longer than this. */
    public static void join(Thread thread, Duration limit) {
        try {
            Checks.check(thread.join(limit), thread.getName() + " did not finish");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
