package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Holds an ordinary turn on its worker at intervals, after it has worked out a mob's next state and before it claims
 * anything: whichever turn comes first once a stall is due, one at a time. Counts all turns, by worker and by mob, and
 * what the others got done during each stall.
 *
 * <p>A held worker sleeps, so it keeps its worker and its mob busy but not a core. Workers call it. The server thread
 * begins and stops it, and reads the results once {@link #isStopped} says so. Only v3 has such turns, which
 * {@link TurnObserver} hands on.
 */
final class MobStalls {
    /** In place of the time of the next stall. */
    private static final long NEVER = Long.MAX_VALUE;
    private static final long HELD = Long.MAX_VALUE - 1;

    /** A turn that is or was held. */
    static final class Stall {
        /** The mob's network ID. */
        final int entity;
        final long startNanos;
        private volatile boolean over;

        Stall(int entity, long startNanos) {
            this.entity = entity;
            this.startNanos = startNanos;
        }

        /** Set before the turn goes on, so what was there before this is true didn't wait for the turn. Any thread. */
        boolean isOver() {
            return this.over;
        }
    }

    /** What others than the mobs' turns have done so far. */
    record Progress(long hostTicks, long hopperTransfers, long generatedTerrain) {
    }

    /** The turns of one worker, which alone writes them. */
    static final class WorkerTurns {
        private final Thread worker;
        private final AtomicLong drafts = new AtomicLong();
        private final AtomicLong turns = new AtomicLong();

        private WorkerTurns(Thread worker) {
            this.worker = worker;
        }

        String worker() {
            return this.worker.getName();
        }

        long turns() {
            return this.turns.get();
        }

        long drafts() {
            return this.drafts.get();
        }
    }

    private final Map<UUID, HubMob> mobs;
    private final long stallMillis;
    private final long everyNanos;
    private final Supplier<Progress> progress;

    /** In the order of the workers' first turns. Only ever added to. */
    private final List<WorkerTurns> workers = new CopyOnWriteArrayList<>();
    private final ThreadLocal<WorkerTurns> ownTurns = ThreadLocal.withInitial(() -> {
        WorkerTurns turns = new WorkerTurns(Thread.currentThread());
        this.workers.add(turns);
        return turns;
    });

    /** When the next stall is due by {@code nanoTime}, {@link #HELD} during one, or {@link #NEVER}. */
    private final AtomicLong due = new AtomicLong(NEVER);
    private final CountDownLatch released = new CountDownLatch(1);
    private volatile boolean stopping;
    private volatile @Nullable Stall current;

    /** Written by the worker that holds a turn. {@link #due} hands them on to the next one. */
    private final Distribution durations = new Distribution();
    private final Distribution otherTurns = new Distribution();
    private final Distribution otherWorkers = new Distribution();
    private final Distribution hostTicks = new Distribution();
    private final Distribution hopperTransfers = new Distribution();
    private final Distribution generatedTerrain = new Distribution();
    private int movingStalls;

    /**
     * @param mobs     those whose turns are counted and can be held; any thread may add to them
     * @param progress asked by workers
     */
    MobStalls(Map<UUID, HubMob> mobs, int stallMillis, int everyMillis, Supplier<Progress> progress) {
        this.mobs = mobs;
        this.stallMillis = stallMillis;
        this.everyNanos = TimeUnit.MILLISECONDS.toNanos(everyMillis);
        this.progress = progress;
    }

    /** From now on turns are held, unless the run is the control. */
    void begin() {
        if (this.stallMillis > 0) {
            this.due.set(System.nanoTime());
        }
    }

    /** Holds no other turn. One that is held stays so for its time. */
    void stop() {
        this.stopping = true;
        this.cancelDue();
    }

    private void cancelDue() {
        long next;
        do {
            next = this.due.get();
        } while (next != HELD && !this.due.compareAndSet(next, NEVER));
    }

    /** Whether no turn is held and none will be. */
    boolean isStopped() {
        return this.stopping && this.due.get() == NEVER;
    }

    /** {@link #stop} that also lets go of the held turn, when the server goes down. Any number of times. */
    void release() {
        this.stop();
        this.released.countDown();
    }

    /** The turn that is held, or null. Any thread. */
    @Nullable Stall current() {
        return this.current;
    }

    List<WorkerTurns> workers() {
        return this.workers;
    }

    /** A turn has worked out the mob's next state. On its worker, which this may hold. */
    void drafted(UUID mob, Vec3 published, Vec3 planned) {
        WorkerTurns own = this.ownTurns.get();
        own.drafts.setRelease(own.drafts.getPlain() + 1);
        HubMob known = this.mobs.get(mob);
        if (known == null) {
            return;
        }
        long next = this.due.get();
        if (next == NEVER || next == HELD || System.nanoTime() - next < 0 || !this.due.compareAndSet(next, HELD)) {
            return;
        }
        this.hold(own, known, !published.equals(planned));
    }

    /** A turn has published it. On the same worker. */
    void published(UUID mob) {
        HubMob known = this.mobs.get(mob);
        if (known != null) {
            WorkerTurns own = this.ownTurns.get();
            own.turns.setRelease(own.turns.getPlain() + 1);
            known.turns.incrementAndGet();
        }
    }

    private void hold(WorkerTurns own, HubMob mob, boolean moving) {
        long[] turnsBefore = this.workers.stream().mapToLong(WorkerTurns::turns).toArray();
        Progress before = this.progress.get();
        Stall stall = new Stall(mob.entity, System.nanoTime());
        this.current = stall;
        boolean cutShort;
        try {
            cutShort = this.released.await(this.stallMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            throw new AssertionError("a held turn was interrupted", e);
        } finally {
            stall.over = true;
            this.current = null;
        }

        long end = System.nanoTime();
        if (!cutShort) {
            this.durations.add(end - stall.startNanos);
            this.movingStalls += moving ? 1 : 0;
            this.noteOthers(own, turnsBefore, before);
        }

        long next = Math.max(stall.startNanos + this.everyNanos, end);
        this.due.set(next);
        if (this.stopping) {
            this.cancelDue();
        }
    }

    private void noteOthers(WorkerTurns own, long[] turnsBefore, Progress before) {
        long turns = 0;
        int active = 0;
        for (int i = 0; i < this.workers.size(); i++) {
            WorkerTurns worker = this.workers.get(i);
            long done = worker.turns() - (i < turnsBefore.length ? turnsBefore[i] : 0);
            if (worker != own && done > 0) {
                turns += done;
                active++;
            }
        }
        this.otherTurns.add(turns);
        this.otherWorkers.add(active);

        Progress after = this.progress.get();
        this.hostTicks.add(after.hostTicks - before.hostTicks);
        this.hopperTransfers.add(after.hopperTransfers - before.hopperTransfers);
        this.generatedTerrain.add(after.generatedTerrain - before.generatedTerrain);
    }

    /** How many turns were held for their whole time. */
    long count() {
        return this.durations.count();
    }

    /** What happened in the stalls, each as a distribution over them. */
    JsonObject report() {
        JsonObject json = new JsonObject();
        json.add("duration", this.durations.millis());
        json.addProperty("withPlannedMove", this.movingStalls);
        json.add("otherMobTurns", this.otherTurns.counts());
        json.add("otherWorkersWithMobTurns", this.otherWorkers.counts());
        json.add("hostTicks", this.hostTicks.counts());
        json.add("hopperTransfers", this.hopperTransfers.counts());
        json.add("generatedTerrainJobs", this.generatedTerrain.counts());
        return json;
    }
}
