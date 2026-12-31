package com.synsenetwork.vanadium.locate;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class AsyncLocateTest {
    private final AtomicBoolean serverStopped = new AtomicBoolean();
    private final AsyncLocate searches = new AsyncLocate(Runnable::run, this.serverStopped::get, 4);

    @AfterEach
    void stopSearches() {
        this.searches.stop();
    }

    @Test
    void runsWorkOnSearchThreadAndDeliversResult() {
        assertFalse(isSearchThread());
        AtomicBoolean ranOnTaskThread = new AtomicBoolean();
        AtomicReference<@Nullable String> result = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        boolean submitted = this.searches.submit(() -> false, () -> {
            ranOnTaskThread.set(isSearchThread());
            return "found";
        }, result::set, failure -> fail("unexpected error: " + failure), done::countDown);
        assertTrue(submitted);
        await(done, "async task timed out");
        assertTrue(ranOnTaskThread.get(), "work did not run on a SearchThread");
        assertEquals("found", result.get());
    }

    private static boolean isSearchThread() {
        return Thread.currentThread() instanceof AsyncLocate.SearchThread;
    }

    @Test
    void suppressesResultWhenCancelledDuringWork() {
        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean delivered = new AtomicBoolean();
        AtomicReference<@Nullable Throwable> error = new AtomicReference<>();
        assertTrue(this.searches.submit(cancelled::get, () -> {
            entered.countDown();
            await(release);
            return "stale";
        }, _ -> delivered.set(true), error::set, done::countDown));

        await(entered);
        cancelled.set(true);
        release.countDown();
        await(done);
        assertFalse(delivered.get(), "cancelled task must not deliver result");
        assertNull(error.get());
    }

    @Test
    void ignoresCancellationExceptionAndReportsUnexpectedErrors() {
        CountDownLatch cancelDone = new CountDownLatch(1);
        AtomicReference<@Nullable Throwable> cancelError = new AtomicReference<>();
        assertTrue(this.searches.submit(() -> false, () -> {
            throw new CancellationException("shutdown");
        }, _ -> fail("must not deliver"), cancelError::set, cancelDone::countDown));
        await(cancelDone);
        assertNull(cancelError.get(), "CancellationException must not report an error");

        CountDownLatch failDone = new CountDownLatch(1);
        AtomicReference<@Nullable Throwable> caught = new AtomicReference<>();
        assertTrue(this.searches.submit(() -> false, () -> {
            throw new IllegalStateException("boom");
        }, _ -> fail("must not deliver"), caught::set, failDone::countDown));
        await(failDone);
        assertNotNull(caught.get());
        assertEquals("boom", caught.get().getMessage());
    }

    @Test
    void stoppingInterruptsASearch() {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicBoolean arrived = new AtomicBoolean();
        this.searches.locate("endless", () -> {
            entered.countDown();
            try {
                Thread.sleep(Long.MAX_VALUE);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
            return "found";
        }, _ -> arrived.set(true));
        await(entered);
        assertFalse(this.searches.isStopped());
        assertEquals(1, this.searches.inFlight());

        this.searches.stop();
        assertTrue(this.searches.isStopped());
        assertTrue(interrupted.get(), "the search went on");
        assertFalse(arrived.get(), "a search that was interrupted found something");
        assertEquals(0, this.searches.inFlight());
        assertFalse(this.searches.submit(() -> false, () -> "found", _ -> {
        }, _ -> {
        }, () -> {
        }), "a search began after the end");
    }

    /**
     * A server ends its loop some time before it says that it stops, and from then on runs what it is given at once.
     */
    @Test
    void nothingArrivesOnceTheServerHasStopped() {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean arrived = new AtomicBoolean();
        this.searches.locate("late", () -> {
            entered.countDown();
            await(release);
            return "found";
        }, _ -> arrived.set(true));
        await(entered);
        this.serverStopped.set(true);
        release.countDown();

        await(() -> this.searches.inFlight() == 0, "the search did not end");
        assertFalse(arrived.get(), "a stopped server got what a search found");
    }
}
