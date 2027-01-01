package com.synsenetwork.vanadium.structure;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Vanilla's generator has no mixin here. {@code EndCityChecks} assembles real cities in the live fixture. */
final class EndCityShipTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Both are in the middle of their city when one gets its ship, and when the other looks for its own. */
    @Test
    void attemptsOnTwoThreadsShareNothing() {
        CyclicBarrier step = new CyclicBarrier(2);
        Threads.runTogether(2, LIMIT, index -> new EndCityShip().during(() -> {
            Threads.await(step);
            if (index == 0) {
                EndCityShip.current().setCreated(true);
            }
            Threads.await(step);
            assertEquals(index == 0, EndCityShip.current().isCreated());
            Threads.await(step);
        }));
    }

    @Test
    void anAttemptInsideAnotherHasItsOwn() {
        EndCityShip outer = new EndCityShip();
        EndCityShip inner = new EndCityShip();
        outer.during(() -> {
            EndCityShip.current().setCreated(true);
            inner.during(() -> {
                assertSame(inner, EndCityShip.current());
                assertFalse(EndCityShip.current().isCreated());
            });
            assertSame(outer, EndCityShip.current());
            assertTrue(EndCityShip.current().isCreated());
        });
    }

    @Test
    void aFailedAttemptLeavesNothing() {
        IllegalStateException failure = new IllegalStateException("a template is broken");
        EndCityShip outer = new EndCityShip();
        outer.during(() -> {
            assertSame(failure, assertThrows(IllegalStateException.class, () -> new EndCityShip().during(() -> {
                EndCityShip.current().setCreated(true);
                throw failure;
            })));
            assertSame(outer, EndCityShip.current());
            assertFalse(outer.isCreated());
        });
        assertThrows(IllegalStateException.class, EndCityShip::current);
    }
}
