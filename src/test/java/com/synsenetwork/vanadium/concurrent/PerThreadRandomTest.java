package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.tick.TickThread;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.util.RandomSource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

final class PerThreadRandomTest {
    @Test
    void randomSourceCachesPerInstanceOnTickThreadsAndOwnerThread() throws Exception {
        PerThreadRandomSource first = new PerThreadRandomSource(1234);
        PerThreadRandomSource second = new PerThreadRandomSource(5678);
        assertSame(first.current(), first.current());
        assertNotSame(first.current(), second.current());
        first.setSeed(42);
        long ownerFirst = first.nextLong();
        first.setSeed(42);
        assertEquals(ownerFirst, first.nextLong());

        FutureTask<?> checks = new FutureTask<>(() -> checkOnTickThread(first, second), null);
        TickThread worker = new TickThread("PerThreadRandomTest-Worker") {
            @Override
            public void run() {
                checks.run();
            }
        };
        worker.start();
        checks.get(5, TimeUnit.SECONDS);
    }

    /** The thread keeps the stream of the source it last drew from. */
    private static void checkOnTickThread(PerThreadRandomSource first, PerThreadRandomSource second) {
        TickThread worker = (TickThread) Thread.currentThread();
        RandomSource firstStream = first.current();
        assertSame(firstStream, first.current());
        assertSame(first, worker.randomOwner);
        assertSame(firstStream, worker.random);
        firstStream.setSeed(99);
        long firstValue = first.nextLong();

        RandomSource secondStream = second.current();
        assertNotSame(firstStream, secondStream);
        assertSame(second, worker.randomOwner);
        secondStream.setSeed(77);
        long secondValue = second.nextLong();

        // Switching back restores the first instance's stream instead of sharing one.
        assertSame(firstStream, first.current());
        first.setSeed(99);
        assertEquals(firstValue, first.nextLong());
        second.setSeed(77);
        assertEquals(secondValue, second.nextLong());
    }

    @Test
    void randValueIsolatesTickThreadsServerThreadAndOtherThreads() {
        PerThreadRandValue.setServerThread(Thread.currentThread());
        try {
            PerThreadRandValue.set(null, 111);
            assertEquals(111, PerThreadRandValue.get(null));

            Map<Thread, Integer> seen = new ConcurrentHashMap<>();
            List<Runnable> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                int value = 1000 + i;
                tasks.add(() -> {
                    PerThreadRandValue.set(null, value);
                    seen.put(Thread.currentThread(), PerThreadRandValue.get(null));
                });
            }
            try (WorkerPool pool = new WorkerPool(4)) {
                pool.runWave(tasks);
            }

            // The caller may have run a task as well.
            assertEquals(seen.getOrDefault(Thread.currentThread(), 111), PerThreadRandValue.get(null));
            for (Map.Entry<Thread, Integer> entry : seen.entrySet()) {
                if (entry.getKey() instanceof TickThread worker) {
                    assertEquals(entry.getValue(), worker.randValue);
                }
            }
        } finally {
            PerThreadRandValue.setServerThread(null);
        }
    }
}
