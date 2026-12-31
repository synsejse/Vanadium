package com.synsenetwork.vanadium.featurebench;

import com.sun.management.ThreadMXBean;
import com.synsenetwork.vanadium.live.FixtureOutput;
import com.synsenetwork.vanadium.live.FixtureProperties;
import com.synsenetwork.vanadium.live.LiveServer;
import it.unimi.dsi.fastutil.booleans.BooleanConsumer;
import jdk.jfr.Recording;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.Writer;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Paired steady-state measurements of a feature that is off and on; JFR runs separately from the timing samples. Write
 * errors throw, and {@link #requireSelection} fails a run whose {@code bench.filter} selected no case.
 */
final class Measurements implements AutoCloseable {
    /** Off, then on. */
    private static final boolean[] ARMS = {false, true};
    private static final double WARMUP_SECONDS = 2;
    private static final double SAMPLE_SECONDS = 0.25;
    private static final double RECORDED_SECONDS = 2;

    /** The shortest wait for a monitor, and the shortest time parked, that a recording keeps. */
    private static final Duration RECORDED_WAIT = Duration.ofMillis(1);

    /**
     * The build's {@code bench.*} properties; tests pass their own.
     *
     * @param filter a regular expression over whole case names; an empty one selects every case
     * @param rounds pairs of samples for each case
     * @param scale  makes every phase of a case longer (above 1) or shorter
     * @param jfr    whether each arm is recorded after its samples
     */
    record Settings(String filter, int rounds, double scale, boolean jfr) {
        static Settings ofRun() {
            return new Settings(FixtureProperties.text("vanadium.bench.filter"),
                    FixtureProperties.integer("vanadium.bench.rounds"),
                    Double.parseDouble(FixtureProperties.text("vanadium.bench.scale")),
                    FixtureProperties.flag("vanadium.bench.jfr"));
        }
    }

    /** Totals so far: CPU time in nanoseconds, and the bytes that the caller and the workers allocated. */
    private record Snapshot(long callerCpu, long workerCpu, long allocated) {
    }

    private final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private final Path output;
    private final Settings settings;
    private final Pattern filter;
    private final Writer samples;

    /** Every case there is, selected or not. */
    private final List<String> cases = new ArrayList<>();
    private int selected;

    /** The latest result, kept so that the JIT can't leave out the work that made it. */
    private volatile @Nullable Object kept;

    /** Writes {@code samples.csv} into the output folder. */
    Measurements(Path output, Settings settings) throws IOException {
        this(output, settings, null);
    }

    /**
     * @param output  the folder for the recordings
     * @param samples where the samples go; null for {@code samples.csv} in the output folder
     */
    Measurements(Path output, Settings settings, @Nullable Writer samples) throws IOException {
        this.output = output;
        this.settings = settings;
        this.filter = pattern(settings.filter());
        this.samples = samples != null ? samples
                : Files.newBufferedWriter(Files.createDirectories(output).resolve("samples.csv"));
        FixtureOutput.line(this.samples,
                "case,enabled,round,operations,wall_ns,caller_cpu_ns,worker_cpu_ns,allocated_bytes");
        this.threads.setThreadCpuTimeEnabled(true);
        this.threads.setThreadAllocatedMemoryEnabled(true);
    }

    private static Pattern pattern(String filter) {
        try {
            return Pattern.compile(filter.isEmpty() ? ".*" : filter);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("bench.filter '" + filter + "' is not a valid regular expression", e);
        }
    }

    /**
     * Measures a case, unless the filter leaves it out, and ends with the feature on.
     *
     * @param select    turns the feature on or off
     * @param operation what is measured, over and over
     */
    void compare(String name, BooleanConsumer select, Runnable operation) throws IOException {
        this.cases.add(name);
        if (!this.filter.matcher(name).matches()) {
            return;
        }

        this.selected++;
        System.out.println("FEATURE_BENCH_START " + name);
        for (boolean on : ARMS) {
            select.accept(on);
            this.runFor(operation, WARMUP_SECONDS);
        }
        this.sample(name, select, operation);
        if (this.settings.jfr()) {
            this.record(name, select, operation);
        }
        select.accept(true);
        System.out.println("FEATURE_BENCH_DONE " + name);
    }

    /** Alternating AB/BA pairs: off first in even rounds, on first in odd ones. */
    private void sample(String name, BooleanConsumer select, Runnable operation) throws IOException {
        for (int round = 0; round < this.settings.rounds(); round++) {
            for (int arm = 0; arm < 2; arm++) {
                boolean on = ((round + arm) & 1) != 0;
                select.accept(on);
                Snapshot before = this.snapshot();
                long start = System.nanoTime();
                long operations = this.runFor(operation, SAMPLE_SECONDS);
                long elapsed = System.nanoTime() - start;
                Snapshot after = this.snapshot();

                FixtureOutput.line(this.samples, FixtureOutput.csv(List.of(name, on, round, operations, elapsed,
                        after.callerCpu() - before.callerCpu(), after.workerCpu() - before.workerCpu(),
                        after.allocated() - before.allocated())));
                this.samples.flush();
            }
        }
    }

    private void record(String name, BooleanConsumer select, Runnable operation) throws IOException {
        for (boolean on : ARMS) {
            select.accept(on);
            try (Recording recording = LiveServer.recording()) {
                recording.enable("jdk.JavaMonitorEnter").withThreshold(RECORDED_WAIT);
                recording.enable("jdk.ThreadPark").withThreshold(RECORDED_WAIT);
                recording.start();
                this.runFor(operation, RECORDED_SECONDS);
                recording.stop();
                recording.dump(this.output.resolve(name + (on ? "-on.jfr" : "-off.jfr")));
            }
        }
    }

    /** Repeats the operation for so many seconds, by the run's scale, and at least once. Returns how often it ran. */
    private long runFor(Runnable operation, double seconds) {
        long end = System.nanoTime() + (long) (seconds * this.settings.scale() * 1e9);
        long operations = 0;
        do {
            operation.run();
            operations++;
        } while (System.nanoTime() < end);
        return operations;
    }

    private Snapshot snapshot() {
        long[] workers = Arrays.stream(this.threads.getAllThreadIds()).filter(this::isWorker).toArray();
        long caller = Thread.currentThread().threadId();
        long workerCpu = 0;
        long allocated = Math.max(0, this.threads.getThreadAllocatedBytes(caller));
        for (long worker : workers) {
            // A worker that has ended meanwhile has -1 of both.
            workerCpu += Math.max(0, this.threads.getThreadCpuTime(worker));
            allocated += Math.max(0, this.threads.getThreadAllocatedBytes(worker));
        }
        return new Snapshot(this.threads.getThreadCpuTime(caller), workerCpu, allocated);
    }

    /** Whether the thread is a wave's worker; not once it has ended. */
    private boolean isWorker(long threadId) {
        ThreadInfo thread = this.threads.getThreadInfo(threadId);
        return thread != null && thread.getThreadName().startsWith("Vanadium-Worker-");
    }

    /** Takes what an operation made: the JIT may leave out work whose result nobody uses. */
    void keep(Object result) {
        this.kept = result;
    }

    /** After every case: a filter that matched none of them is a mistake, not an empty benchmark. */
    void requireSelection() {
        if (this.selected == 0) {
            throw new IllegalStateException("bench.filter '" + this.settings.filter()
                    + "' matched no feature benchmark case; cases: " + String.join(", ", this.cases));
        }
    }

    @Override
    public void close() throws IOException {
        this.samples.close();
    }
}
