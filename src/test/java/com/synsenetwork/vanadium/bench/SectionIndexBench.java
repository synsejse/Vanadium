package com.synsenetwork.vanadium.bench;

import com.sun.management.ThreadMXBean;
import com.synsenetwork.vanadium.entity.EntitySectionIndex;
import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import org.jctools.maps.NonBlockingHashMapLong;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Box queries over a populated entity section index: the column layout against the previous two-map layout (column Ys
 * plus a per-section lookup). Synthetic; no Minecraft server or performance assertions.
 */
public final class SectionIndexBench {
    private static final int WARMUP_MILLIS = 500;

    /** Queries between two looks at the clock while a thread warms up. */
    private static final int WARMUP_ROUND = 1_000;

    /** Queries per thread. */
    private static final int MEASURED = 200_000;

    /** Chunks per side, centred on 0 so queries cross negative coordinates. */
    private static final int AREA = 48;

    /** A 35-block target search and a push. */
    private static final List<Query> QUERIES = List.of(new Query("target35", 35), new Query("push", 1));

    /** Consumed at the end so the queries aren't eliminated by the JIT. */
    private static final LongAdder SINK = new LongAdder();

    /** @param radius in blocks, around a random point; each query adds vanilla's 2-block grace */
    private record Query(String name, int radius) {
    }

    /** What a layout is asked for. */
    @FunctionalInterface
    private interface Index {
        void query(AABB box, AbortableIterationConsumer<EntitySection<EntityAccess>> output);
    }

    /** An index and what the output calls it. */
    private record Layout(String name, Index index) {
    }

    /** Averages per query. */
    private record Result(double nanos, long bytes, double sections) {
    }

    /** Counts the sections that queries visit: each holds one entity. */
    private static final class SectionCounter implements AbortableIterationConsumer<EntitySection<EntityAccess>> {
        private long visited;

        @Override
        public Continuation accept(EntitySection<EntityAccess> section) {
            this.visited += section.size();
            return Continuation.CONTINUE;
        }
    }

    /** The previous layout: chunk key → sorted Ys, and section key → section. */
    private static final class LegacyIndex {
        private final NonBlockingHashMapLong<EntitySection<EntityAccess>> sections = new NonBlockingHashMapLong<>();
        private final NonBlockingHashMapLong<int[]> columns = new NonBlockingHashMapLong<>();

        private void put(long key, EntitySection<EntityAccess> section) {
            this.sections.put(key, section);
            long chunk = ChunkPos.pack(SectionPos.x(key), SectionPos.z(key));
            int y = SectionPos.y(key);
            int[] ys = this.columns.get(chunk);
            if (ys == null) {
                ys = new int[0];
            }

            int at = 0;
            while (at < ys.length && unsigned(ys[at]) < unsigned(y)) {
                at++;
            }
            int[] next = new int[ys.length + 1];
            System.arraycopy(ys, 0, next, 0, at);
            next[at] = y;
            System.arraycopy(ys, at, next, at + 1, ys.length - at);
            this.columns.put(chunk, next);
        }

        /** Y's position in vanilla's packed section key order. */
        private static int unsigned(int y) {
            return y & 0xFFFFF;
        }

        /**
         * Vanilla's section box around {@code box}, as {@link EntitySectionIndex#forEachAccessibleNonEmpty} uses it.
         */
        private void forEachAccessibleNonEmpty(AABB box,
                                               AbortableIterationConsumer<EntitySection<EntityAccess>> output) {
            int minX = SectionPos.posToSectionCoord(box.minX - 2);
            int minY = SectionPos.posToSectionCoord(box.minY - 4);
            int minZ = SectionPos.posToSectionCoord(box.minZ - 2);
            int maxX = SectionPos.posToSectionCoord(box.maxX + 2);
            int maxY = SectionPos.posToSectionCoord(box.maxY);
            int maxZ = SectionPos.posToSectionCoord(box.maxZ + 2);

            for (int x = minX; x <= maxX; x++) {
                if (minZ < 0 && maxZ >= 0) {
                    for (int z = 0; z <= maxZ; z++) {
                        if (this.visitColumn(x, z, minY, maxY, output)) {
                            return;
                        }
                    }
                    for (int z = minZ; z < 0; z++) {
                        if (this.visitColumn(x, z, minY, maxY, output)) {
                            return;
                        }
                    }
                } else {
                    for (int z = minZ; z <= maxZ; z++) {
                        if (this.visitColumn(x, z, minY, maxY, output)) {
                            return;
                        }
                    }
                }
            }
        }

        /** Returns true when the visitor asked to abort. */
        private boolean visitColumn(int x, int z, int minY, int maxY,
                                    AbortableIterationConsumer<EntitySection<EntityAccess>> output) {
            int[] ys = this.columns.get(ChunkPos.pack(x, z));
            if (ys == null) {
                return false;
            }

            for (int y : ys) {
                if (y < minY || y > maxY) {
                    continue;
                }

                EntitySection<EntityAccess> section = this.sections.get(SectionPos.asLong(x, y, z));
                if (section != null && !section.isEmpty() && section.getStatus().isAccessible()
                        && output.accept(section).shouldAbort()) {
                    return true;
                }
            }
            return false;
        }
    }

    private SectionIndexBench() {
    }

    public static void main(String[] args) {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);

        long[] keys = sectionKeys();
        EntityAccess entity = entity();
        EntitySectionIndex<EntityAccess> current = new EntitySectionIndex<>();
        LegacyIndex legacy = new LegacyIndex();
        for (long key : keys) {
            EntitySection<EntityAccess> section = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
            section.add(entity);
            current.getOrCreate(key, _ -> section);
            legacy.put(key, section);
        }
        List<Layout> layouts = List.of(new Layout("column", current::forEachAccessibleNonEmpty),
                new Layout("two-map", legacy::forEachAccessibleNonEmpty));

        System.out.println("warmupMs=" + WARMUP_MILLIS + " measured=" + MEASURED + "/thread sections=" + keys.length
                + " area=" + AREA + "x" + AREA + " cpus=" + Runtime.getRuntime().availableProcessors()
                + " java=" + System.getProperty("java.version"));
        System.out.println("query,threads,layout,ns/query,bytes/query,sections/query");
        for (Query query : QUERIES) {
            for (int threads : new int[]{1, 4}) {
                for (Layout layout : layouts) {
                    Result result = measure(layout.index, query.radius, threads, bean);
                    System.out.println(String.format(Locale.ROOT, "%s,%d,%s,%.1f,%d,%.2f", query.name, threads,
                            layout.name, result.nanos, result.bytes, result.sections));
                }
            }
        }
        System.out.println("sink=" + SINK.sum());
    }

    /** About 70% of columns hold sections, mostly one or two around the surface, sometimes a cave one. */
    private static long[] sectionKeys() {
        SplittableRandom random = new SplittableRandom(7);
        LongList keys = new LongArrayList();
        for (int x = -AREA / 2; x < AREA / 2; x++) {
            for (int z = -AREA / 2; z < AREA / 2; z++) {
                if (random.nextInt(10) >= 7) {
                    continue;
                }

                keys.add(SectionPos.asLong(x, 4, z));
                if (random.nextInt(3) == 0) {
                    keys.add(SectionPos.asLong(x, 3 + random.nextInt(3) * 2 - 2, z));
                }
                if (random.nextInt(8) == 0) {
                    keys.add(SectionPos.asLong(x, -2, z));
                }
            }
        }
        return keys.toLongArray();
    }

    /** One that is only there to be counted. */
    private static EntityAccess entity() {
        Class<?>[] types = {EntityAccess.class};
        return (EntityAccess) Proxy.newProxyInstance(SectionIndexBench.class.getClassLoader(), types,
                (_, method, _) -> {
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    return method.getReturnType() == int.class ? 0 : null;
                });
    }

    /** Queries on so many threads, which begin together once all of them are warm. */
    private static Result measure(Index index, int radius, int threads, ThreadMXBean bean) {
        CountDownLatch warm = new CountDownLatch(threads);
        LongAdder nanos = new LongAdder();
        LongAdder bytes = new LongAdder();
        LongAdder sections = new LongAdder();
        Threads.runTogether(threads, Duration.ofMinutes(5), thread -> {
            long warmUpEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WARMUP_MILLIS);
            do {
                SINK.add(query(index, radius, thread + 100, WARMUP_ROUND));
            } while (System.nanoTime() < warmUpEnd);
            warm.countDown();
            check(warm.await(60, TimeUnit.SECONDS), "bench warmup timed out");

            long id = Thread.currentThread().threadId();
            long bytesBefore = bean.getThreadAllocatedBytes(id);
            long start = System.nanoTime();
            long visited = query(index, radius, thread, MEASURED);
            nanos.add(System.nanoTime() - start);
            bytes.add(bean.getThreadAllocatedBytes(id) - bytesBefore);
            sections.add(visited);
        });

        SINK.add(sections.sum());
        long queries = (long) MEASURED * threads;
        return new Result((double) nanos.sum() / queries, bytes.sum() / queries, (double) sections.sum() / queries);
    }

    /** Queries around so many random points. Returns how many sections that visited. */
    private static long query(Index index, int radius, int seed, int count) {
        SplittableRandom random = new SplittableRandom(seed);
        SectionCounter sections = new SectionCounter();
        int span = AREA * 16 - 2 * (radius + 2);
        for (int i = 0; i < count; i++) {
            int x = random.nextInt(span) - span / 2;
            int z = random.nextInt(span) - span / 2;
            int y = 64 + random.nextInt(-8, 8);
            // Both layouts get the same box, one allocation per query.
            index.query(new AABB(x - radius, y - 4, z - radius, x + radius, y + 4, z + radius), sections);
        }
        return sections.visited;
    }
}
