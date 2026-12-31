package com.synsenetwork.vanadium.bench;

import com.sun.management.ThreadMXBean;
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;

import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

/**
 * Standalone micro-benchmark of the tick scheduler hot path (no Minecraft). Run via {@code ./gradlew benchScheduler}.
 */
public final class SchedulerBench {
    /** Consumed at the end so the loaded task's work isn't eliminated by the JIT. */
    private static final LongAdder SINK = new LongAdder();

    /** A few microseconds of CPU per chunk, so loaded waves are barrier-bound. */
    private static final int SPIN = 200;
    private static final int ISOLATION = 2;

    /** The ticking area is (2 * RADIUS)^2 chunks. */
    private static final int RADIUS = 16;

    /** Ticks of each kind, as {@link #MEASURED}. */
    private static final int WARMUP = 2000;
    private static final int MEASURED = 5000;

    private SchedulerBench() {
    }

    public static void main(String[] args) {
        int threads = Runtime.getRuntime().availableProcessors();
        try (WorkerPool pool = new WorkerPool(threads)) {
            TickScheduler scheduler = new TickScheduler(pool, new WaveDiagnostics(System.out::println), ISOLATION);
            RegionGrid grid = new RegionGrid(Stage.CHUNK);
            // Measures the scheduler's overhead, not a task's cost.
            Runnable noop = () -> {
            };
            Runnable loaded = SchedulerBench::burn;
            for (int i = 0; i < WARMUP; i++) {
                tick(scheduler, grid, noop);
                tick(scheduler, grid, loaded);
            }

            ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            bean.setThreadAllocatedMemoryEnabled(true);
            // Snapshot the warmed thread set once so the before/after totals cover the same threads.
            long[] threadIds = bean.getAllThreadIds();
            long bytesBefore = allocated(bean, threadIds);
            long noopStart = System.nanoTime();
            for (int i = 0; i < MEASURED; i++) {
                tick(scheduler, grid, noop);
            }
            long noopNanos = System.nanoTime() - noopStart;
            long noopBytes = allocated(bean, threadIds) - bytesBefore;
            long loadedStart = System.nanoTime();
            for (int i = 0; i < MEASURED; i++) {
                tick(scheduler, grid, loaded);
            }
            long loadedNanos = System.nanoTime() - loadedStart;

            System.out.println("threads=" + threads + " isolation=" + ISOLATION + " areaChunks=" + 4 * RADIUS * RADIUS
                    + " ticks=" + MEASURED + " spin=" + SPIN);
            System.out.println("  noop   alloc/tick = " + noopBytes / MEASURED + " bytes");
            System.out.println(String.format(Locale.ROOT, "  noop   time/tick  = %.1f us",
                    noopNanos / 1000.0 / MEASURED));
            System.out.println(String.format(Locale.ROOT, "  loaded time/tick  = %.1f us  (sink=%d)",
                    loadedNanos / 1000.0 / MEASURED, SINK.sum()));
        }
    }

    private static void burn() {
        long acc = 0;
        for (int i = 0; i < SPIN; i++) {
            acc += (i * 31L + 7L) ^ (acc >> 1);
        }
        SINK.add(acc);
    }

    private static void tick(TickScheduler scheduler, RegionGrid grid, Runnable task) {
        scheduler.begin(grid);
        for (int x = -RADIUS; x < RADIUS; x++) {
            for (int z = -RADIUS; z < RADIUS; z++) {
                grid.enqueue(x, z, task);
            }
        }
        scheduler.run(grid);
    }

    /** What these threads have allocated in all; the bean says -1 for one that has ended. */
    private static long allocated(ThreadMXBean bean, long[] threadIds) {
        long total = 0;
        for (long bytes : bean.getThreadAllocatedBytes(threadIds)) {
            if (bytes > 0) {
                total += bytes;
            }
        }
        return total;
    }
}
