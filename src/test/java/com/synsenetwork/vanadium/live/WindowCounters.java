package com.synsenetwork.vanadium.live;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import org.jspecify.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * What the ticks of one measurement window took: vanilla's own {@code tickServer} durations, which MSPT tools show, and
 * the CPU time, allocations and garbage collections meanwhile. The CPU time of each Java thread counts for its role;
 * that of the whole process also has GC, JIT and native threads in it. Only the server thread calls this.
 */
public final class WindowCounters {
    /** Name prefix of the threads that simulate clients, whose work isn't the server's. */
    public static final String CLIENT_THREADS = "Test-Client-";
    private static final double BYTES_PER_MEGABYTE = 1048576.0;

    /** What a thread is there for. */
    private enum Role { SERVER, WORKER, C2ME, NETWORK, CLIENT, OTHER }

    /** What a thread has used, since its start or in one window. */
    private record ThreadUse(String name, long cpuNanos, long allocatedBytes) {
        ThreadUse since(@Nullable ThreadUse before) {
            if (before == null) {
                return this;
            }
            return new ThreadUse(this.name, this.cpuNanos - before.cpuNanos,
                    this.allocatedBytes - before.allocatedBytes);
        }

        ThreadUse plus(ThreadUse other) {
            return new ThreadUse(this.name, this.cpuNanos + other.cpuNanos,
                    this.allocatedBytes + other.allocatedBytes);
        }
    }

    /** All counters at one moment, the threads by their ID. */
    private record Snapshot(long nanoTime, long processNanos, Map<Long, ThreadUse> threads, long gcCount,
                            long gcMillis) {
    }

    private final MinecraftServer server;
    private final long serverThread = Thread.currentThread().threadId();
    private final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private final OperatingSystemMXBean system =
            (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    /** What each thread used in all windows so far, by its name. */
    private final Map<String, ThreadUse> totals = new HashMap<>();

    /** Null before the first window. */
    private @Nullable Snapshot start;

    public WindowCounters(MinecraftServer server) {
        this.server = server;
        this.threads.setThreadCpuTimeEnabled(true);
        this.threads.setThreadAllocatedMemoryEnabled(true);
    }

    public void begin() {
        this.start = this.snapshot();
    }

    /**
     * Ends the window.
     *
     * @param extra what else to say about it, after the counters
     * @return the window's row: a value for each column, or null where it has none
     */
    public Map<String, @Nullable Number> end(TickLog log, Map<String, ? extends @Nullable Number> extra) {
        Snapshot start = Objects.requireNonNull(this.start, "no window has begun");
        Snapshot end = this.snapshot();
        long[] cpu = new long[Role.values().length];
        long allocated = 0;
        for (Map.Entry<Long, ThreadUse> thread : end.threads.entrySet()) {
            ThreadUse use = thread.getValue().since(start.threads.get(thread.getKey()));
            cpu[this.role(thread.getKey(), use.name).ordinal()] += use.cpuNanos;
            allocated += use.allocatedBytes;
            this.totals.merge(use.name, use, ThreadUse::plus);
        }

        int ticks = log.size();
        long[] durations = log.sortedDurations();
        long wall = end.nanoTime - start.nanoTime;
        long process = end.processNanos - start.processNanos;

        Map<String, @Nullable Number> row = new LinkedHashMap<>();
        row.put("ticks", ticks);
        row.put("wall_ms", wall / 1e6);
        row.put("tps", wall > 0 ? ticks * 1e9 / wall : 0.0);
        row.put("tick_mean_ms", ticks == 0 ? 0.0 : Arrays.stream(durations).sum() / 1e6 / ticks);
        row.put("tick_p50_ms", percentileMillis(durations, 0.50));
        row.put("tick_p95_ms", percentileMillis(durations, 0.95));
        row.put("tick_p99_ms", percentileMillis(durations, 0.99));
        row.put("tick_max_ms", percentileMillis(durations, 1));

        row.put("process_cpu_ms", process / 1e6);
        row.put("server_cpu_ms", cpu[Role.SERVER.ordinal()] / 1e6);
        row.put("worker_cpu_ms", cpu[Role.WORKER.ordinal()] / 1e6);
        row.put("c2me_cpu_ms", cpu[Role.C2ME.ordinal()] / 1e6);
        row.put("network_cpu_ms", cpu[Role.NETWORK.ordinal()] / 1e6);
        row.put("client_cpu_ms", cpu[Role.CLIENT.ordinal()] / 1e6);
        row.put("other_thread_cpu_ms", cpu[Role.OTHER.ordinal()] / 1e6);

        // Without the simulated clients, which share the process.
        row.put("cpu_per_tick_ms", ticks == 0 ? 0.0 : (process - cpu[Role.CLIENT.ordinal()]) / 1e6 / ticks);
        row.put("cores_busy", wall > 0 ? (double) process / wall : 0.0);
        row.put("allocated_mb", allocated / BYTES_PER_MEGABYTE);
        row.put("gc_count", end.gcCount - start.gcCount);
        row.put("gc_ms", end.gcMillis - start.gcMillis);
        row.putAll(extra);
        return row;
    }

    private static double percentileMillis(long[] sorted, double percentile) {
        if (sorted.length == 0) {
            return 0;
        }
        return sorted[Math.min(sorted.length - 1, (int) (percentile * sorted.length))] / 1e6;
    }

    private Snapshot snapshot() {
        Map<Long, ThreadUse> uses = new HashMap<>();
        long[] ids = this.threads.getAllThreadIds();
        long[] cpu = this.threads.getThreadCpuTime(ids);
        long[] allocated = this.threads.getThreadAllocatedBytes(ids);
        ThreadInfo[] infos = this.threads.getThreadInfo(ids);
        for (int i = 0; i < ids.length; i++) {
            // A thread that has just ended has neither.
            if (infos[i] != null && cpu[i] >= 0) {
                uses.put(ids[i], new ThreadUse(infos[i].getThreadName(), cpu[i], Math.max(0, allocated[i])));
            }
        }

        // The sum of every collector's bean: ZGC's cycles, and the pauses inside those cycles. This is no pause time;
        // compare pauses with gc.log (mixed.gcLog) or JFR's GC events.
        long gcCount = 0;
        long gcMillis = 0;
        for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            gcCount += Math.max(0, collector.getCollectionCount());
            gcMillis += Math.max(0, collector.getCollectionTime());
        }
        return new Snapshot(System.nanoTime(), this.system.getProcessCpuTime(), uses, gcCount, gcMillis);
    }

    private Role role(long id, String name) {
        if (id == this.serverThread) {
            return Role.SERVER;
        }
        if (name.startsWith("Vanadium-Worker-")) {
            return Role.WORKER;
        }
        if (name.toLowerCase(Locale.ROOT).contains("c2me")) {
            return Role.C2ME;
        }
        if (name.startsWith("Netty ")) {
            return Role.NETWORK;
        }
        return name.startsWith(CLIENT_THREADS) ? Role.CLIENT : Role.OTHER;
    }

    /** What is loaded in all dimensions, at the end of a window. */
    public Map<String, Number> world() {
        int entities = 0;
        int[] categories = new int[MobCategory.values().length];
        int villagers = 0;
        int items = 0;
        int chunks = 0;
        for (ServerLevel level : this.server.getAllLevels()) {
            chunks += level.getChunkSource().getLoadedChunksCount();
            for (Entity entity : level.getAllEntities()) {
                entities++;
                categories[entity.getType().getCategory().ordinal()]++;
                if (entity instanceof Villager) {
                    villagers++;
                }
                if (entity instanceof ItemEntity) {
                    items++;
                }
            }
        }

        Map<String, Number> world = new LinkedHashMap<>();
        world.put("entities", entities);
        world.put("monsters", categories[MobCategory.MONSTER.ordinal()]);
        world.put("creatures", categories[MobCategory.CREATURE.ordinal()]);
        world.put("ambient", categories[MobCategory.AMBIENT.ordinal()]);
        world.put("water", categories[MobCategory.WATER_CREATURE.ordinal()]
                + categories[MobCategory.WATER_AMBIENT.ordinal()]
                + categories[MobCategory.UNDERGROUND_WATER_CREATURE.ordinal()]
                + categories[MobCategory.AXOLOTLS.ordinal()]);
        world.put("villagers", villagers);
        world.put("items", items);
        world.put("loaded_chunks", chunks);
        return world;
    }

    /** What each thread used in all windows so far, the busiest first. */
    public void writeThreads(Path file) throws IOException {
        List<ThreadUse> busiest = new ArrayList<>(this.totals.values());
        busiest.sort(Comparator.comparingLong(ThreadUse::cpuNanos).reversed());
        try (BufferedWriter out = Files.newBufferedWriter(file)) {
            FixtureOutput.line(out, "thread,cpu_ms,allocated_mb");
            for (ThreadUse use : busiest) {
                String quoted = '"' + use.name.replace("\"", "\"\"") + '"';
                FixtureOutput.line(out, FixtureOutput.csv(
                        List.of(quoted, use.cpuNanos / 1e6, use.allocatedBytes / BYTES_PER_MEGABYTE)));
            }
        }
    }
}
