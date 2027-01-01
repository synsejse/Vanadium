package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.core.SectionPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** All sections share one bucket here. */
@Timeout(60)
final class SectionTableTest {
    private final SectionTable<Object> table = new SectionTable<>(1);

    @Test
    void sectionsOfOneBucketKeepTheirOwnValues() {
        long[] sections = {0, -1, Long.MIN_VALUE, Long.MAX_VALUE, SectionPos.asLong(-1, -4, 0),
                SectionPos.asLong(0, -4, -1), SectionPos.asLong(1, 0, 0), SectionPos.asLong(0, 0, 1)};
        Object[] values = new Object[sections.length];
        for (int i = 0; i < sections.length; i++) {
            assertNull(this.table.get(sections[i]));
            values[i] = new Object();
            assertNull(this.table.putIfAbsent(sections[i], values[i]));
            assertSame(values[i], this.table.putIfAbsent(sections[i], new Object()));
        }

        for (int i = 0; i < sections.length; i += 2) {
            this.table.remove(sections[i], values[i]);
        }
        for (int i = 0; i < sections.length; i++) {
            assertSame(i % 2 == 0 ? null : values[i], this.table.get(sections[i]));
        }

        this.table.clear();
        for (long section : sections) {
            assertNull(this.table.get(section));
        }
    }

    @Test
    void aLateRemovalLeavesTheNextValue() {
        // Equal, but not the same.
        Object old = new String("request");
        Object next = new String("request");
        assertNull(this.table.putIfAbsent(0, old));
        this.table.remove(0, next);
        assertSame(old, this.table.get(0));

        this.table.remove(0, old);
        assertNull(this.table.putIfAbsent(0, next));
        this.table.remove(0, old);
        assertSame(next, this.table.get(0));
    }

    /** Each round one of the threads adds the shared value, while all of them change the chain that it is in. */
    @Test
    void oneThreadWinsASectionAndNobodyLosesAnother() {
        int threads = 4;
        int rounds = 500;
        AtomicInteger wins = new AtomicInteger();
        CyclicBarrier barrier = new CyclicBarrier(threads);
        Threads.runTogether(threads, Duration.ofSeconds(30), thread -> {
            Object value = new Object();
            for (int round = 0; round < rounds; round++) {
                Threads.await(barrier);
                assertNull(this.table.putIfAbsent(-1 - thread, value));
                boolean won = this.table.putIfAbsent(0, value) == null;
                if (won) {
                    wins.incrementAndGet();
                }
                assertSame(value, this.table.get(-1 - thread));

                Threads.await(barrier);
                this.table.remove(-1 - thread, value);
                // Does nothing for the others, whose value isn't the one there.
                this.table.remove(0, value);
                assertNull(this.table.get(-1 - thread));

                Threads.await(barrier);
                assertNull(this.table.get(0));
            }
        });
        assertEquals(rounds, wins.get());
    }
}
