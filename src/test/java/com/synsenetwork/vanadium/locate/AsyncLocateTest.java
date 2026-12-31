package com.synsenetwork.vanadium.locate;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class AsyncLocateTest {
    /** What the server thread is given to run. */
    private final BlockingQueue<Runnable> serverThread = new LinkedBlockingQueue<>();
    private final AtomicBoolean serverStopped = new AtomicBoolean();
    private final AsyncLocate searches = new AsyncLocate(this.serverThread::add, this.serverStopped::get, 4);

    @AfterEach
    void stopSearches() {
        this.searches.stop();
    }

    /** Runs what the next search that found something has for the server thread. */
    private void runOnServerThread() throws InterruptedException {
        Runnable arrival = this.serverThread.poll(10, TimeUnit.SECONDS);
        assertNotNull(arrival, "no search found anything");
        arrival.run();
    }

    @Test
    void searchesOnAThreadOfItsOwnAndArrivesOnTheServerThread() throws InterruptedException {
        AtomicBoolean onSearchThread = new AtomicBoolean();
        AtomicReference<@Nullable String> arrived = new AtomicReference<>();
        this.searches.locate("near", () -> {
            onSearchThread.set(Thread.currentThread() instanceof AsyncLocate.SearchThread);
            return "found";
        }, arrived::set);

        this.runOnServerThread();
        assertTrue(onSearchThread.get(), "the search did not run on a SearchThread");
        assertEquals("found", arrived.get());
    }

    @Test
    void aSearchThatFailsLeavesTheOthersAlone() throws InterruptedException {
        this.searches.locate("broken", () -> {
            throw new IllegalStateException("boom");
        }, _ -> fail("a search that failed found something"));

        // With four workers there is one thread, so this one comes after it.
        AtomicReference<@Nullable String> arrived = new AtomicReference<>();
        this.searches.locate("next", () -> "found", arrived::set);
        this.runOnServerThread();
        assertEquals("found", arrived.get());
        assertTrue(this.serverThread.isEmpty());
    }

    @Test
    void stoppingInterruptsASearch() {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        this.searches.locate("endless", () -> {
            entered.countDown();
            try {
                Thread.sleep(Long.MAX_VALUE);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
            return "found";
        }, _ -> fail("a search that was interrupted found something"));
        await(entered);
        assertFalse(this.searches.isStopped());

        this.searches.stop();
        assertTrue(this.searches.isStopped());
        assertTrue(interrupted.get(), "the search went on");

        this.searches.locate("too late", () -> fail("a search began after the end"), _ -> {
        });
        assertTrue(this.serverThread.isEmpty());
    }

    /**
     * A server ends its loop some time before it says that it stops, and from then on runs what it is given at once.
     */
    @Test
    void nothingArrivesOnceTheServerHasStopped() throws InterruptedException {
        this.searches.locate("late", () -> {
            this.serverStopped.set(true);
            return "found";
        }, _ -> fail("a stopped server got what a search found"));
        this.runOnServerThread();
    }
}
