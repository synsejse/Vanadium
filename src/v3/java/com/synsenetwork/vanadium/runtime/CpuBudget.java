package com.synsenetwork.vanadium.runtime;

import org.jspecify.annotations.Nullable;

/**
 * How many threads simulate. All of Vanadium's computing runs on them, long background work too, which may have only a
 * part of them at a time. The rest of the CPU is for Netty, storage, ZGC and the server thread.
 *
 * <p>One worker per physical core, and a quarter of the processors stays free, or more: with SMT the siblings do. A CPU
 * quota lowers the processors that the JVM sees, and so the workers. The shares are chosen, not measured.
 *
 * @param processors what the JVM may use, with its affinity and quota applied
 * @param cores      the physical cores behind them, or null where they are unknown
 * @param workers    at least two, so that one turn that is stuck never stops everyone
 * @param backgroundWorkers how many of the workers may do background work at a time
 */
public record CpuBudget(int processors, @Nullable Integer cores, int workers, int backgroundWorkers) {
    private static final int MIN_WORKERS = 2;
    /** One in so many processors stays free. */
    private static final int FREE_SHARE = 4;
    /** One in so many workers may do background work. */
    private static final int BACKGROUND_SHARE = 4;

    /** For this process, as it is allowed to run now. */
    public static CpuBudget detect() {
        return of(Runtime.getRuntime().availableProcessors(), CpuTopology.cores());
    }

    static CpuBudget of(int processors, @Nullable Integer cores) {
        int free = Math.max(1, processors / FREE_SHARE);
        int spread = cores == null ? processors * 2 / 3 : cores;
        int workers = Math.max(MIN_WORKERS, Math.min(spread, processors - free));
        return new CpuBudget(processors, cores, workers, Math.max(1, workers / BACKGROUND_SHARE));
    }

    /** For the startup log. */
    public String describe() {
        String known = this.cores == null ? "core topology unknown" : this.cores + " physical cores";
        return this.workers + " workers, up to " + this.backgroundWorkers + " of them for background work ("
                + this.processors + " processors, " + known + ")";
    }
}
