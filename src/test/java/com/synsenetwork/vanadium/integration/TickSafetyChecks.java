package com.synsenetwork.vanadium.integration;

import com.google.common.base.Throwables;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.concurrent.PerThreadRandomSource;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.stage.EntityStage;
import com.synsenetwork.vanadium.stage.ScheduledTickStage;
import com.synsenetwork.vanadium.tick.Pace;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.Threads.await;

/** Exercises transformed vanilla classes, and the scheduled-tick stage on a list of its own. */
final class TickSafetyChecks {
    private static final Field BLOCK_EVENTS = Reflection.field(ServerLevel.class, "blockEvents");
    private static final Method LEGACY_NEXT = Reflection.method(LegacyRandomSource.class, "next", int.class);

    private static final BlockPos FIRST = new BlockPos(0, 100, 0);
    private static final BlockPos NEXT = FIRST.offset(1, 0, 0);

    /** What the ticks are of. */
    private static final String TYPE = "test";
    private static final String FAILURE = "expected fixture failure";
    private static final int RANDOM_THREADS = 4;
    private static final Duration RANDOM_LIMIT = Duration.ofSeconds(15);

    private final ServerLevel level;
    private final VanadiumConfig config = Vanadium.config();

    TickSafetyChecks(ServerLevel level) {
        this.level = level;
    }

    void run() {
        this.checkScheduledTicks();
        this.checkPassengers();
        this.checkBlockEvents();
        this.checkRandomPositions();
        this.checkLegacyRandom();
        System.out.println("TICK_SAFETY_CHECKS_PASSED");
    }

    private void checkScheduledTicks() {
        boolean parallel = this.config.parallelScheduledTicks;
        try (WorkerPool pool = new WorkerPool(2)) {
            this.config.parallelScheduledTicks = true;
            TickScheduler scheduler = new TickScheduler(pool, new WaveDiagnostics(System.out::println), 1);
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
        stage.runDue(List.of(new ScheduledTickStage.Source<>(this.level, ticks, time, callback)), new Pace(1),
                Long.MAX_VALUE);
    }

    private void checkPassengers() {
        List<String> previous = this.config.serialEntityTypes;
        try {
            EntityStage stage = LiveServer.vanadium().frame().entities();
            Pig root = new Pig(EntityTypes.PIG, this.level);
            Pig middle = new Pig(EntityTypes.PIG, this.level);
            ArmorStand passenger = new ArmorStand(this.level, 0, 100, 0);
            check(middle.startRiding(root, true, false), "fixture could not mount vehicle");
            check(passenger.startRiding(middle, true, false), "fixture could not mount nested passenger");
            this.config.serialEntityTypes = List.of();
            this.config.refreshSerialRules();
            check(!stage.requiresSerial(root), "ordinary tree unexpectedly serial");
            this.config.serialEntityTypes = List.of("minecraft:armor_stand");
            this.config.refreshSerialRules();
            check(stage.requiresSerial(root), "restricted passenger did not serialize root");
            middle.stopRiding();
            check(!stage.requiresSerial(root), "dismount did not release root");
        } finally {
            this.config.serialEntityTypes = previous;
            this.config.refreshSerialRules();
        }
    }

    private void checkBlockEvents() {
        Set<BlockEventData> events = Reflection.get(BLOCK_EVENTS, this.level);
        this.level.blockEvent(FIRST, Blocks.PISTON, 0, 0);
        this.level.blockEvent(NEXT, Blocks.PISTON, 0, 0);
        this.level.blockEvent(FIRST, Blocks.PISTON, 0, 0);
        check(events.size() == 2, "duplicate block event admitted");
        check(events.iterator().next().equals(new BlockEventData(FIRST, Blocks.PISTON, 0, 0)), "event order changed");
        this.level.clearBlockEvents(new BoundingBox(0, 100, 0, 1, 100, 0));
        check(events.isEmpty(), "event clear failed");
    }

    private void checkRandomPositions() {
        check(this.level.getRandom() instanceof PerThreadRandomSource, "level random is not per-thread");
        PerThreadRandomSource random = (PerThreadRandomSource) this.level.getRandom();
        Set<RandomSource> streams =
                Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        Threads.runTogether(RANDOM_THREADS, RANDOM_LIMIT, _ -> {
            for (int i = 0; i < 4096; i++) {
                BlockPos pos = this.level.getBlockRandomPos(32, 64, -48, 15);
                check(pos.getX() >= 32 && pos.getX() < 48 && pos.getY() >= 64 && pos.getY() < 80
                        && pos.getZ() >= -48 && pos.getZ() < -32, "random position outside its section");
                random.nextInt(16);
            }
            streams.add(random.current());
        });
        check(streams.size() == RANDOM_THREADS && !streams.contains(random.current()),
                "threads shared a random stream");
    }

    /**
     * {@code LegacyRandomSource} must stay lock-free on {@code next()} and safe under concurrent calls without
     * throwing.
     */
    private void checkLegacyRandom() {
        check(!Modifier.isSynchronized(LEGACY_NEXT.getModifiers()),
                "LegacyRandomSource.next(int) is still synchronized");
        LegacyRandomSource shared = new LegacyRandomSource(12345);
        Threads.runTogether(RANDOM_THREADS, RANDOM_LIMIT, index -> {
            for (int i = 0; i < 8192; i++) {
                shared.nextInt(100);
                if (i % 64 == 0) {
                    shared.nextGaussian();
                }
                if (i % 1024 == 0) {
                    shared.setSeed(index * 31L + i);
                }
            }
        });
    }
}
