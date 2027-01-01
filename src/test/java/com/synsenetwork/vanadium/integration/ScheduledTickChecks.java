package com.synsenetwork.vanadium.integration;

import com.google.common.base.Throwables;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.diagnostics.WaveWatchdog;
import com.synsenetwork.vanadium.stage.ScheduledTickStage;
import com.synsenetwork.vanadium.tick.TaskPace;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.Threads.await;

/** The scheduled-tick stage on a list of ticks of its own: some that are due together, that follow and that fail. */
final class ScheduledTickChecks {
    private static final BlockPos FIRST = new BlockPos(0, 100, 0);
    private static final BlockPos NEXT = FIRST.offset(1, 0, 0);

    /** What the ticks are of. */
    private static final String TYPE = "test";
    private static final String FAILURE = "expected fixture failure";

    private final ServerLevel level;
    private final VanadiumConfig config = Vanadium.config();

    ScheduledTickChecks(ServerLevel level) {
        this.level = level;
    }

    void run() {
        boolean parallel = this.config.parallelScheduledTicks;
        try (WorkerPool pool = new WorkerPool(2)) {
            this.config.parallelScheduledTicks = true;
            TickScheduler scheduler = new TickScheduler(pool, new WaveWatchdog(System.out::println), 1);
            ScheduledTickStage stage = new ScheduledTickStage(scheduler);
            LevelTicks<String> ticks = new LevelTicks<>(_ -> true);
            ticks.addContainer(new ChunkPos(0, 0), new LevelChunkTicks<>());
            ticks.addContainer(new ChunkPos(2, 0), new LevelChunkTicks<>());
            this.checkPendingTicks(stage, ticks);

            CountDownLatch both = new CountDownLatch(2);
            for (int x : List.of(0, 32)) {
                ticks.schedule(new ScheduledTick<>(TYPE, new BlockPos(x, 100, 0), 1, x));
            }
            AtomicInteger calls = new AtomicInteger();
            // A stage that has measured no wave yet uses both threads, however little work there is.
            this.runDue(new ScheduledTickStage(scheduler), ticks, 1, (pos, type) -> {
                both.countDown();
                await(both, "the wave could not run two callbacks at once");
                ticks.schedule(new ScheduledTick<>(type, pos, 2, pos.getX()));
                calls.incrementAndGet();
            });
            check(calls.get() == 2 && ticks.count() == 2, "follow-up scheduling lost ticks");

            this.checkFailure(stage, ticks);
            this.config.parallelScheduledTicks = false;
            ticks.schedule(new ScheduledTick<>(TYPE, FIRST, 3, 0));
            this.runDue(stage, ticks, 3, (_, _) -> calls.incrementAndGet());
            check(calls.get() == 3, "serial fallback failed");
        } finally {
            this.config.parallelScheduledTicks = parallel;
        }
    }

    /** Ticks of one wave are pending until they run, can be copied until the wave is over, and cancelled. */
    private void checkPendingTicks(ScheduledTickStage stage, LevelTicks<String> ticks) {
        BlockPos cancelled = FIRST.offset(2, 0, 0);
        ticks.schedule(new ScheduledTick<>(TYPE, FIRST, 0, 0));
        ticks.schedule(new ScheduledTick<>(TYPE, NEXT, 0, 1));
        ticks.schedule(new ScheduledTick<>(TYPE, cancelled, 0, 2));
        List<BlockPos> ran = new ArrayList<>();
        this.runDue(stage, ticks, 0, (pos, type) -> {
            ran.add(pos);
            check(!ticks.willTickThisTick(pos, type), "executing tick still pending");
            if (!pos.equals(FIRST)) {
                return;
            }

            check(ticks.willTickThisTick(NEXT, type), "next tick disappeared before execution");
            ticks.copyArea(new BoundingBox(0, 100, 0, 1, 100, 0), new Vec3i(32, 0, 0));
            check(ticks.hasScheduledTick(FIRST.offset(32, 0, 0), type), "copy lost executed tick");
            check(ticks.hasScheduledTick(NEXT.offset(32, 0, 0), type), "copy lost pending tick");
            ticks.clearArea(new BoundingBox(cancelled));
            check(!ticks.willTickThisTick(cancelled, type), "cleared tick still pending");
        });
        check(ran.equals(List.of(FIRST, NEXT)), "callback order/cancellation failed: " + ran);
        ticks.clearArea(new BoundingBox(32, 0, 0, 47, 255, 15));
    }

    private void checkFailure(ScheduledTickStage stage, LevelTicks<String> ticks) {
        try {
            this.runDue(stage, ticks, 2, (_, _) -> {
                throw new IllegalStateException(FAILURE);
            });
            throw new AssertionError("callback failure swallowed");
        } catch (RuntimeException e) {
            check(FAILURE.equals(Throwables.getRootCause(e).getMessage()), "wrong callback failure");
        }
        check(!ticks.willTickThisTick(FIRST, TYPE), "failed wave leaked bookkeeping");
    }

    private void runDue(ScheduledTickStage stage, LevelTicks<String> ticks, long time,
                        BiConsumer<BlockPos, String> callback) {
        stage.runDue(List.of(new ScheduledTickStage.Source<>(this.level, ticks, time, callback)), new TaskPace(1),
                Long.MAX_VALUE);
    }
}
