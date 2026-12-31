package com.synsenetwork.vanadium.config;

import org.jspecify.annotations.Nullable;

/**
 * How many threads {@code workers} asks for on this machine.
 * <p>
 * Auto uses one worker per system physical core, and leaves one available processor for the server thread, which joins
 * every wave: min(cores, available processors - 1), at least one. With SMT the server thread takes a spare sibling and
 * every core keeps a worker; without SMT it takes a core. Workers beyond the cores share them with SMT siblings, mostly
 * spin, and measured slower (48 of 72 threads: -11% in combat). A CPU quota (cgroup {@code cpu.max},
 * {@code -XX:ActiveProcessorCount}) lowers the available processors and caps the count the same way. Where the topology
 * is unknown, auto keeps two thirds of the available processors. Explicit values clamp to 2..max(2, available
 * processors).
 */
public final class WorkerCount {
    private WorkerCount() {
    }

    public static int resolve(int workers) {
        return resolve(workers, Runtime.getRuntime().availableProcessors(), workers <= 0 ? CpuTopology.cores() : null);
    }

    /**
     * {@code availableProcessors} has the JVM's process or quota limit applied; {@code cores} are the system's physical
     * ones, or null where they are unknown.
     */
    static int resolve(int workers, int availableProcessors, @Nullable Integer cores) {
        if (workers > 0) {
            return Math.clamp(workers, 2, Math.max(2, availableProcessors));
        }
        if (cores == null) {
            return Math.max(1, availableProcessors * 2 / 3);
        }
        return Math.max(1, Math.min(cores, availableProcessors - 1));
    }

    /** How {@code workers = 0} was resolved, for the startup log. */
    public static String describeAuto() {
        int processors = Runtime.getRuntime().availableProcessors();
        Integer cores = CpuTopology.cores();
        if (cores == null) {
            return "two thirds of " + processors + " processors; core topology unknown";
        }
        return cores + " system cores; " + processors + " JVM processors";
    }
}
