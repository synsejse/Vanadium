package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class PushInboxTest {
    private final PushInbox inbox = new PushInbox();

    /** What the inbox has handed out. */
    private double x;
    private double y;
    private double z;

    @Test
    void tracksEmptyTransitionsAndClearsOnDrain() {
        assertTrue(this.inbox.isEmpty());
        assertFalse(this.inbox.drain(this, (_, _, _, _, _) -> fail("empty inbox drained")));

        assertTrue(this.inbox.add(1.5, -2.0, 0.25, true));
        assertFalse(this.inbox.isEmpty());
        assertFalse(this.inbox.add(0.5, 3.0, -0.25, false));
        assertFalse(this.inbox.isEmpty());

        assertTrue(this.inbox.drain(this, (_, x, y, z, sync) -> {
            assertTrue(sync, "one of the two pushes has to be seen at once");
            // Reentrant add during callback must see an empty inbox and return true.
            assertTrue(this.inbox.isEmpty());
            assertTrue(this.inbox.add(4.0, 5.0, 6.0, false));
            this.x = x;
            this.y = y;
            this.z = z;
        }));
        assertEquals(2.0, this.x);
        assertEquals(1.0, this.y);
        assertEquals(0.0, this.z);

        assertFalse(this.inbox.isEmpty());
        assertTrue(this.inbox.drain(this, (_, x, y, z, sync) -> {
            assertFalse(sync);
            this.x = x;
            this.y = y;
            this.z = z;
        }));
        assertEquals(4.0, this.x);
        assertEquals(5.0, this.y);
        assertEquals(6.0, this.z);
        assertTrue(this.inbox.isEmpty());
    }

    @Test
    void concurrentAddsAndDrainsLoseNoPushesAndCountEmptyTransitions() {
        int writers = 6;
        int pushesPerWriter = 10_000;
        AtomicInteger writing = new AtomicInteger(writers);
        AtomicInteger firstFillers = new AtomicInteger();
        AtomicInteger drains = new AtomicInteger();
        Threads.runTogether(writers + 1, Duration.ofSeconds(30), thread -> {
            if (thread == 0) {
                this.drainWhile(writing, drains);
                return;
            }

            try {
                for (int i = 0; i < pushesPerWriter; i++) {
                    if (this.inbox.add(thread, 1.0, -0.5, false)) {
                        firstFillers.incrementAndGet();
                    }
                }
            } finally {
                writing.decrementAndGet();
            }
        });

        // Writer i pushes by i along x: 1 + 2 + 3 + 4 + 5 + 6.
        assertEquals(21.0 * pushesPerWriter, this.x);
        assertEquals((double) writers * pushesPerWriter, this.y);
        assertEquals(-0.5 * writers * pushesPerWriter, this.z);
        assertTrue(this.inbox.isEmpty());
        // Every empty-to-pending transition is paired 1:1 with a pending-to-empty drain.
        assertEquals(firstFillers.get(), drains.get());
    }

    /** Adds up what the inbox hands out until no writer is left and it is empty. */
    private void drainWhile(AtomicInteger writing, AtomicInteger drains) {
        int spins = 0;
        while (writing.get() > 0 || !this.inbox.isEmpty()) {
            boolean drained = this.inbox.drain(this, (_, x, y, z, _) -> {
                this.x += x;
                this.y += y;
                this.z += z;
                drains.incrementAndGet();
            });
            if (drained) {
                spins = 0;
            } else if ((++spins & 15) == 0) {
                Thread.yield();
            }
        }
    }
}
