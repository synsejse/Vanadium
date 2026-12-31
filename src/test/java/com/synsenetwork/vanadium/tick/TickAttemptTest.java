package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TickAttemptTest {
    private final AtomicInteger asked = new AtomicInteger();

    private final Supplier<CompletableFuture<?>> request = () -> {
        this.asked.incrementAndGet();
        return CompletableFuture.completedFuture(null);
    };

    /** Whether an attempt was running where the work looked. */
    private boolean running;

    /** Whether the attempt around that was still running afterwards. */
    private boolean outerRunning;

    /** Whether the work got past what was missing. */
    private boolean wentOn;

    @Test
    void runsToItsEndWhenNothingIsMissing() {
        assertNull(attempt(() -> this.running = TickAttempt.isRunning()));
        assertTrue(this.running);
        assertFalse(TickAttempt.isRunning());
    }

    private static @Nullable NotLoadedException attempt(Runnable work) {
        return TickAttempt.run(Runnable::run, work);
    }

    @Test
    void endsAtTheFirstThingThatIsMissing() {
        this.assertEndsAtMissing(() -> {
            this.readMissing();
            this.wentOn = true;
        });
        assertFalse(this.wentOn);
        assertFalse(TickAttempt.isRunning());
        assertEquals(0, this.asked.get());
    }

    /** Ends the attempt that it is part of. */
    private void readMissing() {
        throw TickAttempt.end(this.request);
    }

    private void assertEndsAtMissing(Runnable work) {
        NotLoadedException missing = attempt(work);
        assertNotNull(missing);
        assertSame(this.request, missing.request());
    }

    /** A mod that catches everything must not hide it, nor turn what follows from it into a crash. */
    @Test
    void endsAlsoWhenSomebodyCatchesTheEnd() {
        this.assertEndsAtMissing(() -> catchEverything(this::readMissing));
        this.assertEndsAtMissing(() -> {
            catchEverything(this::readMissing);
            throw new IllegalStateException("nothing there");
        });
    }

    private static void catchEverything(Runnable work) {
        try {
            work.run();
        } catch (Throwable _) {
            // As a mod may do.
        }
    }

    @Test
    void failsLikeAnyOtherWork() {
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> attempt(() -> {
            throw new IllegalStateException("broken");
        }));
        assertEquals("broken", failure.getMessage());
        assertFalse(TickAttempt.isRunning());
    }

    /** A block update within a tick ends without ending the tick. */
    @Test
    void anAttemptWithinAnotherEndsAlone() {
        assertNull(attempt(() -> {
            this.assertEndsAtMissing(this::readMissing);
            this.outerRunning = TickAttempt.isRunning();
        }));
        assertTrue(this.outerRunning);
    }

    @Test
    void waitsOnceItIsCommitted() {
        this.running = true;
        assertNull(attempt(() -> {
            assertNull(attempt(() -> {
                TickAttempt.commit();
                this.running = TickAttempt.isRunning();
            }));
            this.outerRunning = TickAttempt.isRunning();
        }));
        assertFalse(this.running);
        assertTrue(this.outerRunning);
    }

    @Test
    void cannotBeCommittedAfterSomethingWasMissing() {
        this.assertEndsAtMissing(() -> {
            catchEverything(this::readMissing);
            TickAttempt.commit();
            this.wentOn = true;
        });
        assertFalse(this.wentOn);
    }

    @Test
    void aCommandWithinItWaits() {
        this.running = true;
        assertNull(attempt(() -> {
            TickAttempt.waiting(() -> this.running = TickAttempt.isRunning());
            catchEverything(() -> TickAttempt.waiting(() -> {
                throw new IllegalStateException("a command fails");
            }));
            this.outerRunning = TickAttempt.isRunning();
        }));
        assertFalse(this.running);
        assertTrue(this.outerRunning);
    }

    @Test
    void aTickAsksForWhatItLacks() {
        assertTrue(tick(() -> {
        }));
        assertEquals(0, this.asked.get());
        assertFalse(tick(this::readMissing));
        assertEquals(1, this.asked.get());
    }

    private static boolean tick(Runnable work) {
        return TickAttempt.tick(Runnable::run, work);
    }

    /** Only the server thread can load a chunk, and only once the wave is over. */
    @Test
    void aTickInAWaveAsksAfterIt() {
        AtomicReference<@Nullable Thread> askedOn = new AtomicReference<>();
        AtomicInteger askedInWave = new AtomicInteger();
        AtomicInteger ended = new AtomicInteger();

        Supplier<CompletableFuture<?>> load = () -> {
            askedOn.set(Thread.currentThread());
            if (CurrentWave.isInWave()) {
                askedInWave.incrementAndGet();
            }
            return this.request.get();
        };
        Runnable reading = () -> {
            throw TickAttempt.end(load);
        };

        CyclicBarrier both = new CyclicBarrier(2);
        Runnable task = () -> {
            await(both);
            if (!tick(reading)) {
                ended.incrementAndGet();
            }
            // Neither thread may have asked before the wave is over.
            await(both);
            askedInWave.addAndGet(this.asked.get());
        };
        try (WorkerPool pool = new WorkerPool(1)) {
            pool.runWave(List.of(task, task));
        }

        assertEquals(2, ended.get());
        assertEquals(2, this.asked.get());
        assertEquals(0, askedInWave.get());
        assertSame(Thread.currentThread(), askedOn.get());
    }
}
