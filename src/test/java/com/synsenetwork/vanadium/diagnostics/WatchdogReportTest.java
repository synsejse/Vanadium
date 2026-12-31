package com.synsenetwork.vanadium.diagnostics;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WatchdogReportTest {
    private final CountDownLatch entered = new CountDownLatch(2);
    private final CountDownLatch release = new CountDownLatch(1);

    private final ExecutorService caller =
            Executors.newSingleThreadExecutor(task -> new Thread(task, "watchdog-caller"));

    /** Each test makes one of the size that it needs. */
    private WorkerPool pool;

    @AfterEach
    void endWave() throws InterruptedException {
        this.release.countDown();
        this.caller.shutdownNow();
        assertTrue(this.caller.awaitTermination(5, TimeUnit.SECONDS));
        this.pool.close();
    }

    @Test
    void watchedRegionWaveNamesStageRegionAndBusyAndIdleWorkers() throws Exception {
        this.pool = new WorkerPool(2);
        Consumer<String> nobody = _ -> {
        };
        try (WaveDiagnostics diagnostics = new WaveDiagnostics(nobody, System::nanoTime)) {
            diagnostics.setThreshold(60_000);
            diagnostics.setDetailed(true);
            TickScheduler scheduler = new TickScheduler(this.pool, new Interactions(this.pool), 2, null);
            scheduler.setDiagnostics(diagnostics);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            grid.selectWorld("test:hung");
            scheduler.begin(grid);
            // Far enough apart to be separate, non-conflicting regions: the caller and one worker run them.
            for (int chunkX : new int[]{0, 64}) {
                grid.enqueue(chunkX, 0, new WaveDiagnostics.NamedTask("example:machine", this::block));
            }
            Future<?> wave = this.caller.submit(() -> scheduler.run(grid));
            await(this.entered);

            Map<String, String> details = WatchdogReport.details(scheduler, Thread.getAllStackTraces());
            assertEquals("2 workers + server thread, isolation 2 chunks", details.get("Scheduler"));
            String summary = details.get("Wave");
            assertTrue(summary.contains("stage=BLOCK_ENTITY isolation=2"), summary);
            assertTrue(details.get("Latest parallel wave").contains("2 participants"), details.toString());
            String busy = details.get("Busy workers");
            for (String expected : List.of("Vanadium-Worker-1 [", "region=test:hung chunks (", "task=example:machine",
                    WatchdogReportTest.class.getName())) {
                assertTrue(busy.contains(expected), busy);
            }
            assertTrue(details.get("Idle workers").contains("Vanadium-Worker-2"), details.toString());

            this.release.countDown();
            wave.get(5, TimeUnit.SECONDS);
        }
    }

    /** A task that takes until the test lets it go. */
    private void block() {
        this.entered.countDown();
        await(this.release, "fixture timeout");
    }

    @Test
    void unwatchedWaveReportsStageProgressAndStacks() throws Exception {
        this.pool = new WorkerPool(1);
        TickScheduler scheduler = new TickScheduler(this.pool, new Interactions(this.pool), 2, null);
        Map<String, String> before = WatchdogReport.details(scheduler, Thread.getAllStackTraces());
        assertEquals("no stage begun yet", before.get("Wave"));
        scheduler.begin(new RegionGrid(Stage.CHUNK));
        // The caller and the worker each claim one task and block in it; the third stays unclaimed.
        List<Runnable> tasks = Collections.nCopies(3, this::block);
        Future<?> wave = this.caller.submit(() -> this.pool.runWave(tasks));
        await(this.entered);

        Map<String, String> details = WatchdogReport.details(scheduler, Thread.getAllStackTraces());
        assertTrue(details.get("Wave").startsWith("stage=CHUNK (the stage last begun"), details.toString());
        assertTrue(details.get("Latest parallel wave")
                .startsWith("0 of 3 tasks finished, 1 unclaimed, 2 participants"), details.toString());
        String busy = details.get("Busy workers");
        assertTrue(busy.contains("Vanadium-Worker-1 [") && busy.contains(WatchdogReportTest.class.getName()), busy);

        this.release.countDown();
        wave.get(5, TimeUnit.SECONDS);
        Map<String, String> finished = WatchdogReport.details(scheduler, Thread.getAllStackTraces());
        assertTrue(finished.get("Latest parallel wave").startsWith("3 of 3 tasks finished, 0 unclaimed"),
                finished.toString());
    }
}
