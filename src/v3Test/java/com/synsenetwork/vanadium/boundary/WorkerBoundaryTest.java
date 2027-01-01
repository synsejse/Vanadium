package com.synsenetwork.vanadium.boundary;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link WorkerBoundary} does on a worker. Whether Minecraft's methods ask it is for the live checks. */
@Timeout(60)
final class WorkerBoundaryTest {
    /** Runs one turn and returns what it threw, or null. */
    private static @Nullable Throwable failureOf(Runnable body) {
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        CountDownLatch ended = new CountDownLatch(1);
        Turn turn = new Turn() {
            @Override
            public void run(TurnHandle handle, int worker) {
                try {
                    body.run();
                } catch (Throwable t) {
                    failure.set(t);
                }
                ended.countDown();
            }

            @Override
            public String toString() {
                return "a test";
            }
        };

        try (TurnPool pool = new TurnPool(1, 1, 1, (_, thrown) -> failure.set(thrown))) {
            TurnHandle handle = pool.admit(TurnPriority.ORDINARY, 0, turn);
            assertNotNull(handle);
            assertTrue(handle.signal());
            await(ended, "the turn did not end");
        }
        return failure.get();
    }

    @Test
    void otherThreadsPass() {
        WorkerBoundary.keepOut("a method");
        WorkerBoundary.keepOutOfChunk("a method", 1, 2);
        assertThrows(IllegalStateException.class, () -> WorkerBoundary.provoke("a method", () -> {
        }));
    }

    /** One test, because the first breach is kept for the life of the process. */
    @Test
    void onlyABreachThatNobodyProvokedCounts() {
        assertNull(failureOf(() -> WorkerBoundary.provoke("a method", () -> WorkerBoundary.keepOut("a method"))));
        assertNull(WorkerBoundary.first());

        Throwable thrown = failureOf(() -> WorkerBoundary.keepOutOfChunk("a method", 1, -2));
        WorkerBreach breach = assertInstanceOf(WorkerBreach.class, thrown);
        assertSame(breach, WorkerBoundary.first());
        assertEquals("a method", breach.access());
        assertEquals("a test", breach.owner());
        assertEquals("Vanadium-Turn-1 called a method for the chunk [1, -2] in a turn of a test", breach.getMessage());
    }

    /** Or the live checks would pass without a guard. */
    @Test
    void aMissingGuardFailsTheCheck() {
        assertInstanceOf(AssertionError.class, failureOf(() -> WorkerBoundary.provoke("a method", () -> {
        })));
        Throwable other = failureOf(() -> WorkerBoundary.provoke("a method",
                () -> WorkerBoundary.keepOut("a later method")));
        assertInstanceOf(AssertionError.class, other);
        assertInstanceOf(WorkerBreach.class, other.getCause());
    }
}
