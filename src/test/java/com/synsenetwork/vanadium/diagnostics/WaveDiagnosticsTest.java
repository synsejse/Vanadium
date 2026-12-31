package com.synsenetwork.vanadium.diagnostics;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.tick.Region;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TestRegions;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WaveDiagnosticsTest {
    private final List<String> reports = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong();

    @Test
    void disabledDiagnosticsDoNotCreateWatches() {
        try (WaveDiagnostics diagnostics = new WaveDiagnostics(this.reports::add, this.clock::get)) {
            diagnostics.setThreshold(0);
            diagnostics.setDetailed(true);
            assertFalse(diagnostics.isDetailed());
            assertNull(diagnostics.watch(Stage.BLOCK_ENTITY, 3));
            diagnostics.poll();
            assertTrue(this.reports.isEmpty());
        }
    }

    @Test
    void reportsBlockedCallerAndWorkerWithLabelsAndRateLimit() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        Runnable blocked = () -> {
            entered.countDown();
            await(release);
            completed.incrementAndGet();
        };
        WorkerPool pool = new WorkerPool(1);
        ExecutorService caller = Executors.newSingleThreadExecutor(task -> new Thread(task, "diagnostic-caller"));
        try (WaveDiagnostics diagnostics = new WaveDiagnostics(this.reports::add, this.clock::get)) {
            diagnostics.setThreshold(100);
            diagnostics.setDetailed(true);
            Region left = TestRegions.region(-2, 0, new WaveDiagnostics.NamedTask("example:machine", blocked));
            Region right = TestRegions.region(0, 0, new WaveDiagnostics.NamedTask("minecraft:pig", blocked));
            WaveDiagnostics.Watch watch = diagnostics.watch(Stage.BLOCK_ENTITY, 3);
            Future<?> wave = caller.submit(() -> {
                try (watch) {
                    pool.runWave(watch.wrap(List.of(left, right)));
                }
            });
            await(entered);

            this.clock.set(TimeUnit.MILLISECONDS.toNanos(99));
            diagnostics.poll();
            assertTrue(this.reports.isEmpty());
            this.clock.set(TimeUnit.MILLISECONDS.toNanos(100));
            diagnostics.poll();
            assertEquals(1, this.reports.size());
            String report = this.reports.getFirst();
            for (String expected : List.of("BLOCK_ENTITY", "region=chunks (-2,0)..(-2,0)",
                    "region=chunks (0,0)..(0,0)", "example:machine", "minecraft:pig", "diagnostic-caller",
                    "Vanadium-Worker-", "\n  at ")) {
                assertTrue(report.contains(expected), report);
            }
            assertEquals(0, completed.get());

            this.clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
            diagnostics.poll();
            assertEquals(1, this.reports.size());
            this.clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
            diagnostics.poll();
            assertEquals(2, this.reports.size());

            release.countDown();
            wave.get(5, TimeUnit.SECONDS);
            assertEquals(2, completed.get());
            this.clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
            diagnostics.poll();
            assertEquals(2, this.reports.size(), "completed wave was retained");
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            pool.close();
        }
    }

    @Test
    void singleRegionStillRunsInlineAndFailureClearsWatch() {
        try (WorkerPool pool = new WorkerPool(1);
             WaveDiagnostics diagnostics = new WaveDiagnostics(this.reports::add, this.clock::get)) {
            diagnostics.setThreshold(1);
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 2, null);
            scheduler.setDiagnostics(diagnostics);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            scheduler.begin(grid);
            Thread caller = Thread.currentThread();
            grid.enqueue(-1, -1, () -> {
                assertSame(caller, Thread.currentThread());
                this.clock.set(TimeUnit.MILLISECONDS.toNanos(2));
                diagnostics.poll();
                throw new IllegalStateException("fixture");
            });
            assertThrows(IllegalStateException.class, () -> scheduler.run(grid));
            assertEquals(1, this.reports.size());
            assertTrue(this.reports.getFirst().contains("region=chunks (-1,-1)..(-1,-1)"));
            this.clock.addAndGet(TimeUnit.SECONDS.toNanos(31));
            diagnostics.poll();
            assertEquals(1, this.reports.size());
        }
    }
}
