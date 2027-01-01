package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.tick.WorkerThread;
import net.minecraft.util.RandomSource;
import org.junit.jupiter.api.Test;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

final class PerThreadRandomSourceTest {
    @Test
    void everyThreadDrawsFromAStreamOfItsOwn() throws Exception {
        PerThreadRandomSource source = new PerThreadRandomSource(1234);
        RandomSource owners = source.current();
        assertSame(owners, source.current());

        FutureTask<RandomSource> other = new FutureTask<>(source::current);
        new Thread(other).start();
        assertNotSame(owners, other.get(5, TimeUnit.SECONDS));

        FutureTask<RandomSource> onWorker = new FutureTask<>(source::current);
        WorkerThread worker = new WorkerThread("PerThreadRandomSourceTest-Worker") {
            @Override
            public void run() {
                onWorker.run();
            }
        };
        worker.start();
        assertSame(worker.random, onWorker.get(5, TimeUnit.SECONDS));
    }

    @Test
    void seedsTheCallersStream() {
        PerThreadRandomSource source = new PerThreadRandomSource(1234);
        source.setSeed(42);
        long first = source.nextLong();
        source.setSeed(42);
        assertEquals(first, source.nextLong());
    }
}
