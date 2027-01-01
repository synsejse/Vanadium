package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
final class WaitingOwnersTest {
    private static final int OWNERS = 64;

    /** Runs nothing: its owners are never signalled. */
    private final TurnPool pool = new TurnPool(1, OWNERS, 1, (handle, thrown) -> {
    });
    private final List<TurnHandle> owners = new ArrayList<>();

    WaitingOwnersTest() {
        for (int i = 0; i < OWNERS; i++) {
            TurnHandle owner = this.pool.admit(TurnPriority.ORDINARY, 0, (handle, worker) -> {
            });
            assertNotNull(owner);
            this.owners.add(owner);
        }
    }

    @AfterEach
    void closePool() {
        this.pool.close();
    }

    private void assertHasEachOnce(WaitingOwners waiting) {
        Set<TurnHandle> found = Collections.newSetFromMap(new IdentityHashMap<>());
        waiting.forEach(owner -> assertTrue(found.add(owner), "an owner is there twice"));
        assertEquals(OWNERS, found.size());
        assertTrue(found.containsAll(this.owners));
    }

    @Test
    void anOwnerThatAsksAgainIsThereOnce() {
        WaitingOwners waiting = new WaitingOwners();
        for (int time = 0; time < 3; time++) {
            for (TurnHandle owner : this.owners) {
                waiting.add(owner);
            }
        }
        this.assertHasEachOnce(waiting);
    }

    /** Hashes without a difference, with one in the last bit only, and with all bits set. */
    @Test
    void ownersWithTheSameHashAreKeptApart() {
        for (int hash : new int[] {0, 1, -1, Integer.MIN_VALUE}) {
            WaitingOwners waiting = new WaitingOwners();
            for (int time = 0; time < 2; time++) {
                for (int i = 0; i < OWNERS; i++) {
                    waiting.add(this.owners.get(i), i % 2 == 0 ? hash : hash ^ Integer.MIN_VALUE);
                }
            }
            this.assertHasEachOnce(waiting);
        }
    }

    /** All threads add all owners, half of them from the other end, and fight for the same places. */
    @Test
    void threadsThatAddTheSameOwnersLoseAndDoubleNone() {
        int threads = 4;
        int rounds = 300;
        WaitingOwners[] waiting = new WaitingOwners[rounds];
        for (int round = 0; round < rounds; round++) {
            waiting[round] = new WaitingOwners();
        }

        CyclicBarrier barrier = new CyclicBarrier(threads);
        Threads.runTogether(threads, Duration.ofSeconds(30), thread -> {
            for (int round = 0; round < rounds; round++) {
                Threads.await(barrier);
                for (int i = 0; i < OWNERS; i++) {
                    int index = thread % 2 == 0 ? i : OWNERS - 1 - i;
                    waiting[round].add(this.owners.get(index), index % 4);
                }
            }
        });
        for (WaitingOwners each : waiting) {
            this.assertHasEachOnce(each);
        }
    }
}
