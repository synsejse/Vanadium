package com.synsenetwork.vanadium.publication;

import com.synsenetwork.vanadium.live.Threads;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Holds one publisher, or a save cut, at a step, or fails it there, while the others go on. */
final class StepPauses implements StepGate {
    /** What happens to a publisher or {@link StepGate#CUT}, once, when it comes to the step for the given time. */
    static final class Stop {
        private final int publisher;
        private final Step step;
        private final boolean fails;
        private int remaining;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        private Stop(int publisher, Step step, int time, boolean fails) {
            this.publisher = publisher;
            this.step = step;
            this.remaining = time;
            this.fails = fails;
        }

        void awaitEntered() {
            Threads.await(this.entered, "nobody came to " + this.step);
        }

        void release() {
            this.released.countDown();
        }
    }

    /** What a failed step throws. */
    static final class InjectedFailure extends RuntimeException {
    }

    private volatile @Nullable Stop stop;

    Stop holdAt(int publisher, Step step) {
        return this.set(new Stop(publisher, step, 1, false));
    }

    /** @param time 1 for the first time that the publisher comes there */
    void failAt(int publisher, Step step, int time) {
        this.set(new Stop(publisher, step, time, true));
    }

    private Stop set(Stop stop) {
        this.stop = stop;
        return stop;
    }

    @Override
    public void pass(int publisher, Step step) {
        Stop stop = this.stop;
        if (stop == null || stop.publisher != publisher || stop.step != step || --stop.remaining != 0) {
            return;
        }
        if (stop.fails) {
            throw new InjectedFailure();
        }

        stop.entered.countDown();
        Threads.await(stop.released, "was not released from " + step);
    }

    /** Publishes on a thread of its own. */
    static CompletableFuture<PublishResult> publishAsync(Publisher publisher, Plan plan) {
        return runAsync(() -> publisher.publish(plan));
    }

    static <T> CompletableFuture<T> runAsync(Supplier<T> body) {
        return CompletableFuture.supplyAsync(body, task -> Thread.ofPlatform().daemon().start(task));
    }

    static <T> T result(CompletableFuture<T> running) {
        try {
            return running.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new AssertionError("the thread did not finish", e);
        }
    }
}
