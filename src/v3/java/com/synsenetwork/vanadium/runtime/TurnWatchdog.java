package com.synsenetwork.vanadium.runtime;

import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Reports a turn that takes too long, with its owner and its worker's stack, again every half minute, and when its
 * worker is free again. It looks at the running turns from a thread of its own, so an idle or frozen server has nothing
 * to report. Ends nothing: the other workers go on. One per server, which closes it after the pool.
 */
public final class TurnWatchdog implements AutoCloseable {
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long REPORT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);

    /** How long a turn may take. Chosen, not measured: well over the 100 ms of a slow mob. */
    private static final long LIMIT_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** The same for {@link TurnPriority#BACKGROUND}, whose turns are long by nature. */
    private static final long BACKGROUND_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(10);

    /** A turn that was reported and has not ended. Times are since it began. */
    private static final class Stall {
        private final TurnHandle handle;
        private final String owner;
        private long seenNanos;
        private long reportedNanos;

        private Stall(TurnHandle handle) {
            this.handle = handle;
            this.owner = TurnFailure.describeOwner(handle);
        }
    }

    private final Supplier<List<TurnPool.RunningTurn>> running;
    private final Consumer<String> log;
    private final long limitNanos;
    private final long backgroundLimitNanos;
    private final Thread thread;

    /** By worker. The polling thread's. */
    private final Map<Integer, Stall> stalls = new HashMap<>();

    private volatile boolean closed;

    /** @param running the turns that run at the time of the call */
    public TurnWatchdog(Supplier<List<TurnPool.RunningTurn>> running, Consumer<String> log) {
        this(running, log, LIMIT_NANOS, BACKGROUND_LIMIT_NANOS);
    }

    /** For tests, which call {@link #poll} themselves. */
    TurnWatchdog(Supplier<List<TurnPool.RunningTurn>> running, Consumer<String> log, long limitNanos,
            long backgroundLimitNanos) {
        this.running = running;
        this.log = log;
        this.limitNanos = limitNanos;
        this.backgroundLimitNanos = backgroundLimitNanos;
        this.thread = Thread.ofPlatform().daemon().name("Vanadium-Turn-Watchdog").unstarted(this::watch);
    }

    public void start() {
        this.thread.start();
    }

    /** Ends the thread after a last look, which reports the turns that ended with the pool. Doesn't wait for it. */
    @Override
    public void close() {
        this.closed = true;
        LockSupport.unpark(this.thread);
    }

    private void watch() {
        while (!this.closed) {
            LockSupport.parkNanos(this, POLL_NANOS);
            this.poll();
        }
    }

    void poll() {
        List<TurnPool.RunningTurn> turns = this.running.get();
        this.reportReleased(turns);
        for (TurnPool.RunningTurn turn : turns) {
            boolean background = turn.handle().priority() == TurnPriority.BACKGROUND;
            if (turn.nanos() < (background ? this.backgroundLimitNanos : this.limitNanos)) {
                continue;
            }

            Stall stall = this.stalls.get(turn.worker());
            if (stall == null) {
                stall = new Stall(turn.handle());
                this.stalls.put(turn.worker(), stall);
            } else if (turn.nanos() - stall.reportedNanos < REPORT_INTERVAL_NANOS) {
                stall.seenNanos = turn.nanos();
                continue;
            }
            stall.seenNanos = turn.nanos();
            stall.reportedNanos = turn.nanos();
            this.log.accept(describe(stall, turn.thread()));
        }
    }

    private void reportReleased(List<TurnPool.RunningTurn> turns) {
        Iterator<Map.Entry<Integer, Stall>> entries = this.stalls.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<Integer, Stall> entry = entries.next();
            Stall stall = entry.getValue();
            if (isRunning(stall, entry.getKey(), turns)) {
                continue;
            }

            entries.remove();
            this.log.accept(String.format(Locale.ROOT, "Worker %d is free again. The turn of %s took at least %.1f s",
                    entry.getKey() + 1, stall.owner, seconds(stall.seenNanos)));
        }
    }

    /** A later turn of the same owner has run for less time than the one that was seen. */
    private static boolean isRunning(Stall stall, int worker, List<TurnPool.RunningTurn> turns) {
        for (TurnPool.RunningTurn turn : turns) {
            if (turn.worker() == worker) {
                return turn.handle() == stall.handle && turn.nanos() >= stall.seenNanos;
            }
        }
        return false;
    }

    private static String describe(Stall stall, Thread worker) {
        StringBuilder report = new StringBuilder(String.format(Locale.ROOT,
                "A turn of %s has been running for %.1f s on %s [%s]. That owner and this worker are held up, the "
                        + "others go on. It is at:",
                stall.owner, seconds(stall.seenNanos), worker.getName(), worker.getState()));
        for (StackTraceElement frame : worker.getStackTrace()) {
            report.append("\n  at ").append(frame);
        }
        return report.toString();
    }

    private static double seconds(long nanos) {
        return nanos / 1e9;
    }
}
