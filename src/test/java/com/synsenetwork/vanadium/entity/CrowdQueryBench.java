package com.synsenetwork.vanadium.entity;

import com.sun.management.ThreadMXBean;
import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * Push-sized box queries (each entity's own box) in one entity section holding n mobs on flat ground: the full scan
 * Vanadium's copy-on-write section list gets without a grid, against {@link CrowdGrid}'s cells with the scan as
 * fallback. Readers query while writers move entities at full speed (far more moves per query than a tick makes).
 * Synthetic; no Minecraft server or performance assertions.
 */
public final class CrowdQueryBench {
    private static final int WARMUP_MILLIS = 400;

    /** Queries or ticks between two looks at the clock while a thread warms up. */
    private static final int WARMUP_ROUND = 1_000;

    /** Queries per reader. */
    private static final int MEASURED = 200_000;

    /** Ticks per ticking thread. */
    private static final int TICKS = 50_000;
    private static final int TICKING_THREADS = 4;
    private static final Duration LIMIT = Duration.ofMinutes(5);

    private static final int[] MOBS = {10, 50, 200};
    private static final List<Load> LOADS = List.of(new Load(1, 0), new Load(4, 0), new Load(4, 2));

    /** Where a mob's centre may be on X and Z, so that its box stays in the section. */
    private static final double MIN_CENTER = 0.3;
    private static final double MAX_CENTER = 15.7;

    /** Consumed at the end so the queries aren't eliminated by the JIT. */
    private static final LongAdder SINK = new LongAdder();

    /** How a query finds its mobs: in the section's list, or in the cells and only as a fallback in the list. */
    private enum Layout { SCAN, CELLS }

    /** The threads that query a section, and those that move its mobs meanwhile. */
    private record Load(int readers, int writers) {
    }

    /** Averages per query; a tick is a move and a query. */
    private record Result(double nanos, long bytes, double found, double fallbackPercent, double movesPerQuery) {
    }

    /** What a thread's ticks add up to: the time of their moves and queries, and the queries that fell back. */
    private record Ticked(long nanos, long fallbacks) {
    }

    /** What a reader's queries found, and how many of them fell back. */
    private static final class Finds implements AbortableIterationConsumer<EntityAccess> {
        private long count;
        private long fallbacks;

        @Override
        public Continuation accept(EntityAccess entity) {
            this.count++;
            return Continuation.CONTINUE;
        }
    }

    /** A mob whose box writes follow {@code EntityMixin.vanadium$moveInCells}. */
    private static final class Mob implements EntityAccess, CrowdAccess {
        /** Written by the mob's owner and read by every query, without a lock, as an entity's is. */
        private AABB box;
        private volatile CrowdGrid.@Nullable Member<?> crowd;

        private Mob(AABB box) {
            this.box = box;
        }

        private void move(AABB next) {
            CrowdGrid.Member<?> member = this.crowd;
            if (member == null || !member.beginMove(next)) {
                this.box = next;
                return;
            }

            try {
                this.box = next;
            } finally {
                member.endMove();
            }
        }

        @Override
        public CrowdGrid.@Nullable Member<?> vanadium$crowd() {
            return this.crowd;
        }

        @Override
        public void vanadium$setCrowd(CrowdGrid.@Nullable Member<?> member) {
            this.crowd = member;
        }

        @Override
        public AABB getBoundingBox() {
            return this.box;
        }

        @Override
        public int getId() {
            return 0;
        }

        @Override
        public UUID getUUID() {
            return new UUID(0, 0);
        }

        @Override
        public BlockPos blockPosition() {
            return BlockPos.ZERO;
        }

        @Override
        public void setLevelCallback(EntityInLevelCallback callback) {
        }

        @Override
        public Stream<? extends EntityAccess> getSelfAndPassengers() {
            return Stream.of(this);
        }

        @Override
        public Stream<? extends EntityAccess> getPassengersAndSelf() {
            return Stream.of(this);
        }

        @Override
        public void setRemoved(Entity.RemovalReason reason) {
        }

        @Override
        public boolean isRemoved() {
            return false;
        }

        @Override
        public boolean shouldBeSaved() {
            return false;
        }

        @Override
        public boolean isAlwaysTicking() {
            return false;
        }
    }

    /** A section with its mobs. */
    private static final class Setup {
        /** Blocks y -64..-49; mobs stand at -60 as on a superflat world. */
        private static final long KEY = SectionPos.asLong(0, -4, 0);

        private final CopyOnWriteArrayList<EntityAccess> list = new CopyOnWriteArrayList<>();

        /** Null for {@link Layout#SCAN}. */
        private final @Nullable CrowdGrid<EntityAccess> grid;
        private final List<Mob> mobs = new ArrayList<>();

        private Setup(int count, Layout layout) {
            this.grid = layout == Layout.CELLS ? new CrowdGrid<>(KEY, () -> 0) : null;
            for (int i = 0; i < count; i++) {
                SplittableRandom random = new SplittableRandom(i);
                this.mobs.add(new Mob(box(random.nextDouble(MIN_CENTER, MAX_CENTER),
                        random.nextDouble(MIN_CENTER, MAX_CENTER))));
            }
            for (Mob mob : this.mobs) {
                this.add(mob);
            }
        }

        private void add(Mob mob) {
            if (this.grid == null) {
                this.list.add(mob);
                return;
            }

            synchronized (this.grid) {
                this.list.add(mob);
                this.grid.addLocked(mob);
            }
        }

        private void scan(AABB box, AbortableIterationConsumer<EntityAccess> output) {
            for (EntityAccess entity : this.list) {
                if (entity.getBoundingBox().intersects(box) && output.accept(entity).shouldAbort()) {
                    return;
                }
            }
        }

        /** The mobs that one of so many threads moves. */
        private List<Mob> mobsOf(int thread, int threads) {
            List<Mob> own = new ArrayList<>();
            for (int i = thread; i < this.mobs.size(); i += threads) {
                own.add(this.mobs.get(i));
            }
            return own;
        }
    }

    private CrowdQueryBench() {
    }

    public static void main(String[] args) {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);

        System.out.println("warmupMs=" + WARMUP_MILLIS + " measured=" + MEASURED + "/reader cpus="
                + Runtime.getRuntime().availableProcessors() + " java=" + System.getProperty("java.version"));
        System.out.println("Readers only, and stress: 2 extra threads move mobs at full speed while readers query.");
        System.out.println("mobs,readers,writers,layout,ns/query,bytes/query,found/query,fallback%,moves/query");
        for (int mobs : MOBS) {
            for (Load load : LOADS) {
                for (Layout layout : Layout.values()) {
                    Result result = measureQueries(new Setup(mobs, layout), load, bean);
                    System.out.println(String.format(Locale.ROOT, "%d,%d,%d,%s,%.1f,%d,%.2f,%.2f,%.2f", mobs,
                            load.readers, load.writers, layout.name().toLowerCase(Locale.ROOT), result.nanos,
                            result.bytes, result.found, result.fallbackPercent, result.movesPerQuery));
                }
            }
        }

        System.out.println("Ticks: each thread moves one of its own mobs, then queries that mob's box (its push), "
                + "then works busyNs elsewhere.");
        System.out.println("mobs,threads,busyNs,layout,ns/(move+query),bytes/tick,found/query,fallback%");
        for (int mobs : MOBS) {
            for (int busyNanos : new int[]{0, 2_000}) {
                for (Layout layout : Layout.values()) {
                    Result result = measureTicks(new Setup(mobs, layout), busyNanos, bean);
                    System.out.println(String.format(Locale.ROOT, "%d,%d,%d,%s,%.1f,%d,%.2f,%.2f", mobs,
                            TICKING_THREADS, busyNanos, layout.name().toLowerCase(Locale.ROOT), result.nanos,
                            result.bytes, result.found, result.fallbackPercent));
                }
            }
        }
        System.out.println("sink=" + SINK.sum());
    }

    /** Readers query the boxes of random mobs while writers move their own ones. */
    private static Result measureQueries(Setup setup, Load load, ThreadMXBean bean) {
        AtomicBoolean stop = new AtomicBoolean();
        LongAdder moves = new LongAdder();
        List<Thread> writers = new ArrayList<>();
        for (int i = 0; i < load.writers; i++) {
            int writer = i;
            writers.add(Thread.ofPlatform().daemon().start(() -> {
                SplittableRandom random = new SplittableRandom(1000 + writer);
                List<Mob> own = setup.mobsOf(writer, load.writers);
                while (!stop.get()) {
                    Mob mob = own.get(random.nextInt(own.size()));
                    mob.move(stepOf(mob, random));
                    moves.increment();
                }
            }));
        }

        AtomicLong movesAtStart = new AtomicLong();
        CyclicBarrier warm = new CyclicBarrier(load.readers, () -> movesAtStart.set(moves.sum()));
        LongAdder nanos = new LongAdder();
        LongAdder bytes = new LongAdder();
        LongAdder found = new LongAdder();
        LongAdder fallbacks = new LongAdder();
        Threads.runTogether(load.readers, LIMIT, reader -> {
            long warmUpEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WARMUP_MILLIS);
            do {
                SINK.add(query(setup, reader + 100, WARMUP_ROUND).count);
            } while (System.nanoTime() < warmUpEnd);
            warm.await(60, TimeUnit.SECONDS);

            long id = Thread.currentThread().threadId();
            long bytesBefore = bean.getThreadAllocatedBytes(id);
            long start = System.nanoTime();
            Finds finds = query(setup, reader, MEASURED);
            nanos.add(System.nanoTime() - start);
            bytes.add(bean.getThreadAllocatedBytes(id) - bytesBefore);
            found.add(finds.count);
            fallbacks.add(finds.fallbacks);
        });
        long measuredMoves = moves.sum() - movesAtStart.get();
        stop.set(true);
        for (Thread writer : writers) {
            Threads.join(writer, Duration.ofSeconds(30));
        }

        SINK.add(found.sum());
        long queries = (long) MEASURED * load.readers;
        return new Result((double) nanos.sum() / queries, bytes.sum() / queries, (double) found.sum() / queries,
                100.0 * fallbacks.sum() / queries, (double) measuredMoves / queries);
    }

    /** The box of a mob after a small step inside the section. */
    private static AABB stepOf(Mob mob, SplittableRandom random) {
        Vec3 center = mob.box.getCenter();
        double x = Math.clamp(center.x + random.nextDouble(-0.25, 0.25), MIN_CENTER, MAX_CENTER);
        double z = Math.clamp(center.z + random.nextDouble(-0.25, 0.25), MIN_CENTER, MAX_CENTER);
        return box(x, z);
    }

    private static AABB box(double x, double z) {
        return new AABB(x - 0.3, -60, z - 0.3, x + 0.3, -58.05, z + 0.3);
    }

    /** Queries the boxes of so many random mobs. */
    private static Finds query(Setup setup, int seed, int count) {
        SplittableRandom random = new SplittableRandom(seed);
        Finds finds = new Finds();
        CrowdGrid<EntityAccess> grid = setup.grid;
        for (int i = 0; i < count; i++) {
            AABB box = setup.mobs.get(random.nextInt(setup.mobs.size())).box;
            if (grid == null) {
                setup.scan(box, finds);
            } else if (grid.query(box, finds) == null) {
                finds.fallbacks++;
                setup.scan(box, finds);
            }
        }
        return finds;
    }

    /** Entity-tick-shaped loops: each thread owns some of the mobs, moves one of them, then pushes from it. */
    private static Result measureTicks(Setup setup, int busyNanos, ThreadMXBean bean) {
        CyclicBarrier warm = new CyclicBarrier(TICKING_THREADS);
        LongAdder nanos = new LongAdder();
        LongAdder bytes = new LongAdder();
        LongAdder fallbacks = new LongAdder();
        // By thread. The threads count into one cache line, and older results contain what that costs.
        long[] found = new long[TICKING_THREADS];
        Threads.runTogether(TICKING_THREADS, LIMIT, thread -> {
            long warmUpEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WARMUP_MILLIS);
            do {
                tick(setup, thread, busyNanos, WARMUP_ROUND, found);
            } while (System.nanoTime() < warmUpEnd);
            found[thread] = 0;
            warm.await(60, TimeUnit.SECONDS);

            long id = Thread.currentThread().threadId();
            long bytesBefore = bean.getThreadAllocatedBytes(id);
            Ticked ticked = tick(setup, thread, busyNanos, TICKS, found);
            bytes.add(bean.getThreadAllocatedBytes(id) - bytesBefore);
            nanos.add(ticked.nanos);
            fallbacks.add(ticked.fallbacks);
        });

        long hits = LongStream.of(found).sum();
        SINK.add(hits);
        long ticks = (long) TICKS * TICKING_THREADS;
        return new Result((double) nanos.sum() / ticks, bytes.sum() / ticks, (double) hits / ticks,
                100.0 * fallbacks.sum() / ticks, 1);
    }

    /** So many ticks of one thread, which adds what it finds to its element of {@code found}. */
    private static Ticked tick(Setup setup, int thread, int busyNanos, int count, long[] found) {
        SplittableRandom random = new SplittableRandom(thread * 31 + count);
        List<Mob> own = setup.mobsOf(thread, TICKING_THREADS);
        AbortableIterationConsumer<EntityAccess> output = _ -> {
            found[thread]++;
            return Continuation.CONTINUE;
        };
        CrowdGrid<EntityAccess> grid = setup.grid;
        long nanos = 0;
        long fallbacks = 0;

        for (int i = 0; i < count; i++) {
            Mob mob = own.get(random.nextInt(own.size()));
            AABB next = stepOf(mob, random);
            long start = System.nanoTime();
            mob.move(next);
            if (grid == null) {
                setup.scan(next, output);
            } else if (grid.query(next, output) == null) {
                fallbacks++;
                setup.scan(next, output);
            }
            long end = System.nanoTime();

            nanos += end - start;
            if (busyNanos > 0) {
                while (System.nanoTime() - end < busyNanos) {
                    Thread.onSpinWait();
                }
            }
        }
        return new Ticked(nanos, fallbacks);
    }
}
