package com.synsenetwork.vanadium.tick;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/** Synthetic dispatch benchmark; run via {@code ./gradlew benchWorkerPool}. No timing assertions. */
public final class WorkerPoolBench {
    private static final int WARMUP = 2000;
    private static final int MEASURED = 5000;
    private static final int SPIN = 200;
    private static final int WAKE_WARMUP = 50;

    private static final long MINUTE_NANOS = 60_000_000_000L;
    private static final long HOUR_NANOS = 3_600_000_000_000L;

    /** What a wave's tasks do. */
    private enum Workload {
        NOOP,
        BALANCED,

        /** The CPU work of a balanced wave, concentrated into every sixteenth task. */
        UNEVEN
    }

    /** What the workers do when a wave starts. */
    private enum Start {
        SPINNING,

        /** The wave wakes all of them, by the fan-out or by the caller alone (the old serial loop). */
        PARKED,

        /** Woken in advance by {@link WorkerPool#tickStarted} 200 µs before the wave. */
        PREWOKEN
    }

    /** Computes something that takes about as long as its iterations, and keeps it so that they are not dropped. */
    private static final class BurnTask implements Runnable {
        private final int iterations;
        private long value;

        private BurnTask(int iterations) {
            this.iterations = iterations;
        }

        @Override
        public void run() {
            long acc = this.value;
            for (int i = 0; i < this.iterations; i++) {
                acc += (i * 31L + 7L) ^ (acc >> 1);
            }
            this.value = acc;
        }
    }

    /**
     * A task that spins until as many threads have arrived at it. Created by a wave's caller right before the wave,
     * from when it counts the times; the wave's barrier publishes them.
     */
    private static final class Gate implements Runnable {
        private final int participants;
        private final Thread caller = Thread.currentThread();
        private final AtomicInteger arrived = new AtomicInteger();
        private final long begin = System.nanoTime();
        private long lastArrivalNanos;
        private long callerArrivalNanos;

        private Gate(int participants) {
            this.participants = participants;
        }

        @Override
        public void run() {
            long now = System.nanoTime();
            if (Thread.currentThread() == this.caller) {
                this.callerArrivalNanos = now - this.begin;
            }
            if (this.arrived.incrementAndGet() == this.participants) {
                this.lastArrivalNanos = now - this.begin;
            }
            long deadline = now + 5_000_000_000L;
            while (this.arrived.get() < this.participants && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        }
    }

    private WorkerPoolBench() {
    }

    public static void main(String[] args) throws InterruptedException {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        System.out.println("warmup=" + WARMUP + " measured=" + MEASURED + " spin=" + SPIN
                + " java=" + System.getProperty("java.version"));
        System.out.println("workers,tasks,workload,us/wave,bytes/wave");
        long sink = 0;
        for (int workers : new int[]{1, Runtime.getRuntime().availableProcessors()}) {
            for (int count : new int[]{1, 2, 16, 256, 1024}) {
                for (Workload workload : Workload.values()) {
                    sink += measure(bean, workers, count, workload);
                }
            }
        }
        wakeLatency();
        sink += participantCost();
        System.out.println("sink=" + sink);
    }

    /** Returns what the tasks have computed. */
    private static long measure(ThreadMXBean bean, int workers, int count, Workload workload) {
        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            tasks.add(switch (workload) {
                case NOOP -> () -> {
                };
                case BALANCED -> new BurnTask(SPIN);
                case UNEVEN -> new BurnTask(i % 16 == 0 ? SPIN * Math.min(16, count - i) : 0);
            });
        }

        try (WorkerPool pool = new WorkerPool(workers)) {
            for (int i = 0; i < WARMUP; i++) {
                pool.runWave(tasks);
            }
            long[] ids = bean.getAllThreadIds();
            long bytesBefore = allocated(bean, ids);
            long start = System.nanoTime();
            for (int i = 0; i < MEASURED; i++) {
                pool.runWave(tasks);
            }
            long elapsed = System.nanoTime() - start;
            long bytes = allocated(bean, ids) - bytesBefore;
            System.out.println(String.format(Locale.ROOT, "%d,%d,%s,%.3f,%d", workers, count,
                    workload.name().toLowerCase(Locale.ROOT), elapsed / 1000.0 / MEASURED, bytes / MEASURED));
        }

        long computed = 0;
        for (Runnable task : tasks) {
            if (task instanceof BurnTask burn) {
                computed += burn.value;
            }
        }
        return computed;
    }

    /** By all of the threads; one that has ended counts as -1. */
    private static long allocated(ThreadMXBean bean, long[] ids) {
        return LongStream.of(bean.getThreadAllocatedBytes(ids)).filter(bytes -> bytes > 0).sum();
    }

    /**
     * Time for a wave that needs every helper: each task spins until all have arrived, so the wave's wall time is when
     * the last helper joined. "caller" is how long the caller took to reach its own task (its share of the wake-ups).
     */
    private static void wakeLatency() throws InterruptedException {
        System.out.println(
                "workers,start,callerWakes,joined us p50,joined us p90,caller us p50,caller us p90,caller unparks");
        for (int workers : new int[]{24, 48, 72}) {
            if (workers <= Runtime.getRuntime().availableProcessors()) {
                measureWakeLatency(workers, Start.SPINNING, 2);
                measureWakeLatency(workers, Start.PARKED, 2);
                measureWakeLatency(workers, Start.PARKED, Integer.MAX_VALUE);
                measureWakeLatency(workers, Start.PREWOKEN, 2);
            }
        }
    }

    private static void measureWakeLatency(int workers, Start start, int callerWakes) throws InterruptedException {
        long longSpinNanos = start == Start.SPINNING ? MINUTE_NANOS : 2_000_000;
        int rounds = start == Start.SPINNING ? 2000 : 300;
        long[] joined = new long[rounds];
        long[] caller = new long[rounds];
        long unparks = 0;
        try (WorkerPool pool = new WorkerPool(workers, new SpinPolicy(longSpinNanos, MINUTE_NANOS), callerWakes)) {
            for (int round = -WAKE_WARMUP; round < rounds; round++) {
                if (start != Start.SPINNING) {
                    parkAll(pool, workers);
                }
                if (start == Start.PREWOKEN) {
                    pool.tickStarted();
                    long until = System.nanoTime() + 200_000;
                    while (System.nanoTime() < until) {
                        Thread.onSpinWait();
                    }
                }

                Gate gate = new Gate(workers + 1);
                pool.runWave(Collections.nCopies(workers + 1, gate));
                if (round >= 0) {
                    joined[round] = gate.lastArrivalNanos;
                    caller[round] = gate.callerArrivalNanos;
                    unparks += pool.lastCallerUnparks();
                }
            }
        }

        Arrays.sort(joined);
        Arrays.sort(caller);
        System.out.println(String.format(Locale.ROOT, "%d,%s,%s,%.1f,%.1f,%.1f,%.1f,%.1f",
                workers, start.name().toLowerCase(Locale.ROOT), callerWakes == Integer.MAX_VALUE ? "all" : callerWakes,
                joined[rounds / 2] / 1000.0, joined[rounds * 9 / 10] / 1000.0,
                caller[rounds / 2] / 1000.0, caller[rounds * 9 / 10] / 1000.0, (double) unparks / rounds));
    }

    private static void parkAll(WorkerPool pool, int workers) throws InterruptedException {
        pool.tickEnded(HOUR_NANOS, false);
        while (!IntStream.range(0, workers).allMatch(pool::isParked)) {
            Thread.sleep(0, 200_000);
        }
        // Let the last ones settle into park.
        Thread.sleep(1);
    }

    /**
     * Wall time of balanced waves of a given total work by participant count, with spinning workers: the participant
     * cost c in {@link TickScheduler} is about the slope of the wall time once the work per participant no longer
     * dominates. Returns what the tasks have computed.
     */
    private static long participantCost() {
        int workers = Math.min(72, Runtime.getRuntime().availableProcessors());
        int[] participants = IntStream.of(1, 2, 4, 8, 16, 24, 32, 48, 64, 73).filter(p -> p <= workers + 1).toArray();
        System.out.println("participant cost: workers=" + workers + ", 512 balanced tasks per wave, spinning pool");
        StringJoiner header = new StringJoiner(",");
        header.add("work us");
        for (int p : participants) {
            header.add("p=" + p + " us");
        }
        System.out.println(header);

        SpinPolicy spinning = new SpinPolicy(MINUTE_NANOS, MINUTE_NANOS);
        try (WorkerPool pool = new WorkerPool(workers, spinning, WorkerPool.CALLER_WAKES)) {
            // Next to spinning workers, as in the waves: a processor alone is faster.
            BurnTask sample = new BurnTask(100_000);
            double nanosPerIteration = nanosPerIteration(sample);
            long computed = sample.value;

            for (int workMicros : new int[]{10, 50, 200, 1000, 4000}) {
                int iterations = Math.max(1, (int) (workMicros * 1000.0 / 512 / nanosPerIteration));
                List<BurnTask> tasks = new ArrayList<>();
                for (int i = 0; i < 512; i++) {
                    tasks.add(new BurnTask(iterations));
                }

                StringJoiner row = new StringJoiner(",");
                row.add(Integer.toString(workMicros));
                for (int p : participants) {
                    row.add(String.format(Locale.ROOT, "%.1f", microsPerWave(pool, tasks, p)));
                }
                System.out.println(row);
                for (BurnTask task : tasks) {
                    computed += task.value;
                }
            }
            return computed;
        }
    }

    /** On the caller, to size tasks by time. */
    private static double nanosPerIteration(BurnTask task) {
        for (int i = 0; i < 200; i++) {
            task.run();
        }
        long start = System.nanoTime();
        for (int i = 0; i < 200; i++) {
            task.run();
        }
        return (double) (System.nanoTime() - start) / (200 * task.iterations);
    }

    private static double microsPerWave(WorkerPool pool, List<BurnTask> tasks, int participants) {
        for (int i = 0; i < 300; i++) {
            pool.runWave(tasks, null, participants, null);
        }
        int rounds = 1000;
        long start = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            pool.runWave(tasks, null, participants, null);
        }
        return (System.nanoTime() - start) / 1000.0 / rounds;
    }
}
