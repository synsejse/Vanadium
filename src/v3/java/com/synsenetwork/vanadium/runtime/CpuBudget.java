package com.synsenetwork.vanadium.runtime;

import org.jspecify.annotations.Nullable;

/**
 * How many threads simulate. All of Vanadium's computing runs on them, long background work too, which may have only a
 * part of them at a time. The rest of the CPU is for Netty, storage, ZGC and the server thread.
 *
 * <p>One worker per physical core, and a quarter of the processors stays free, or more: with SMT the siblings do. A CPU
 * quota lowers the processors that the JVM sees, and so the workers. The shares are chosen, not measured.
 *
 * <p>For measurements {@code -Dvanadium.workers} and {@code -Dvanadium.backgroundWorkers} replace either number, beyond
 * the cores and the processors too. A value that can't be used stops the server instead of measuring something else.
 *
 * @param processors what the JVM may use, with its affinity and quota applied
 * @param cores      the physical cores behind them, or null where they are unknown
 * @param workers    at least two, so that one turn that is stuck never stops everyone
 * @param backgroundWorkers how many of the workers may do background work at a time
 */
public record CpuBudget(int processors, @Nullable Integer cores, int workers, int backgroundWorkers) {
    private static final String WORKERS_PROPERTY = "vanadium.workers";
    private static final String BACKGROUND_PROPERTY = "vanadium.backgroundWorkers";

    private static final int MIN_WORKERS = 2;
    /**
     * Only for explicit values. The pool gives each worker at least 64 places for owners, and with more workers than
     * this it would have more places than the server asks for.
     */
    private static final int MAX_WORKERS = 1_024;
    /** One in so many processors stays free. */
    private static final int FREE_SHARE = 4;
    /** One in so many workers may do background work. */
    private static final int BACKGROUND_SHARE = 4;

    /**
     * For this process, as it is allowed to run now.
     *
     * @throws IllegalArgumentException if one of the properties is set to a value that can't be used
     */
    public static CpuBudget detect() {
        return of(Runtime.getRuntime().availableProcessors(), CpuTopology.cores(),
                System.getProperty(WORKERS_PROPERTY), System.getProperty(BACKGROUND_PROPERTY));
    }

    /**
     * Apart from {@link #detect} for tests.
     *
     * @param workersText    the property's value, or null where it isn't set
     * @param backgroundText the same for the background workers, whose share is otherwise one of the actual workers
     */
    static CpuBudget of(int processors, @Nullable Integer cores, @Nullable String workersText,
                        @Nullable String backgroundText) {
        int free = Math.max(1, processors / FREE_SHARE);
        int spread = cores == null ? processors * 2 / 3 : cores;
        int workers = workersText == null
                ? Math.max(MIN_WORKERS, Math.min(spread, processors - free))
                : integer(WORKERS_PROPERTY, workersText, MIN_WORKERS, MAX_WORKERS);

        // One worker always stays free of background work.
        int backgroundWorkers = backgroundText == null
                ? Math.max(1, workers / BACKGROUND_SHARE)
                : integer(BACKGROUND_PROPERTY, backgroundText, 1, workers - 1);
        return new CpuBudget(processors, cores, workers, backgroundWorkers);
    }

    private static int integer(String name, String text, int min, int max) {
        try {
            int value = Integer.parseInt(text);
            if (value >= min && value <= max) {
                return value;
            }
        } catch (NumberFormatException _) {
            // Refused below, like a number out of range.
        }
        throw new IllegalArgumentException(
                "-D" + name + " must be an integer in " + min + ".." + max + " here, not '" + text + "'");
    }

    /** For the startup log. */
    public String describe() {
        String known = this.cores == null ? "core topology unknown" : this.cores + " physical cores";
        return this.workers + " workers, up to " + this.backgroundWorkers + " of them for background work ("
                + this.processors + " processors, " + known + ")";
    }
}
