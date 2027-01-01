package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.DeveloperProperties;
import com.synsenetwork.vanadium.tick.TickThread;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Ownership of entities while they tick with no spatial separation (the flat entity wave).
 *
 * <p>Every entity tick owns its vehicle tree for the tick ({@link #tick}), whichever that is after the entity has got
 * on or off a vehicle ({@link #followVehicle}). Anything it changes on another tree is a foreign write: mixins at the
 * mutation points call {@link #enter} and {@link #exit}, which follow {@link OwnerLocks}, so the write waits for the
 * target's own tick and nothing else. Operations two entities start on each other (merging, breeding) own both through
 * {@link #enterPair}. Block changes and other writes to state that entity ticks share call {@link #enterShared} and run
 * one at a time. Pushes, by far the most frequent foreign write in a crowd, never wait: {@link #deferPush} adds them to
 * the target's inbox and the target applies them when it next owns itself, or the wave's end does. Reads of other
 * entities take no lock, as between regions.
 *
 * <p>What a tick creates is its own until it is in the level. A scope would leave the tick's entity open to others
 * while it drops something: a burning shulker box was picked up between losing its contents and disappearing.
 *
 * <p>Whoever opens a scope closes it in a {@code finally}, if one was opened. A thread that ticks no entity needs none,
 * so outside the flat wave every hook does nothing.
 */
public final class Interactions {
    private static final long LOCK_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(
            DeveloperProperties.integer("vanadium.interactionTimeoutMillis", 100, 1, 60_000));

    /** Foreign writes are logged by kind every so many waves, for measurements; 0 disables. */
    private static final long LOG_EVERY_WAVES =
            DeveloperProperties.integer("vanadium.interactionLogWaves", 0, 0, 1_000_000);

    private static final int MAX_FAILED_TICKS = 3;
    private static final long SKIP_WARNING_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long TIMEOUT_WARNING_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60);

    /** What a foreign write changed; indexes {@link #counts}. */
    public enum Write { PUSH, VELOCITY, POSITION, REMOVE, DATA, HURT, MEMORY, PAIR, BLOCK, EXPLOSION, EVENT, OTHER }

    /** One thread's part in the wave. */
    private static final class Context extends OwnerLocks.Context {
        /** Targets whose inbox this thread filled first (one entry per empty-to-full change). */
        private final DeferredQueue.Local<Entity> pushed;

        /**
         * The entity whose tick runs on this thread, and the vehicle tree the thread owns for it; null between ticks.
         */
        private @Nullable Entity self;
        private @Nullable Entity root;

        private Context(DeferredQueue.Local<Entity> pushed) {
            this.pushed = pushed;
        }
    }

    private final WorkerPool pool;
    private final OwnerLocks locks = new OwnerLocks(LOCK_TIMEOUT_NANOS);
    private final DeferredQueue<Entity> impulses = new DeferredQueue<>();

    private volatile boolean active;

    /** The server thread while it runs a wave, and its context then. */
    private volatile @Nullable Thread caller;
    private final Context callerContext = new Context(this.impulses.register(null));

    private final LongAdder[] counts = new LongAdder[Write.values().length];
    private final LongAdder skippedTicks = new LongAdder();
    private final AtomicLong lastSkipWarning = new AtomicLong();

    /** The server thread's, as are the following. */
    private long parallelPushDrains;
    private long reportedTimeouts;
    private long lastTimeoutWarning;
    private long waves;

    /** @param pool applies the pushes that a wave leaves. Its threads must not serve other {@code Interactions}. */
    public Interactions(WorkerPool pool) {
        this.pool = pool;
        Arrays.setAll(this.counts, _ -> new LongAdder());
    }

    /** True on every thread while a flat entity wave runs. */
    public boolean isActive() {
        return this.active;
    }

    /**
     * Server thread: runs {@code wave}, whose tasks call {@link #tick}, then applies pushes nobody consumed before
     * returning, so nothing after the wave reads a velocity without them. Returns what {@code wave} returns.
     */
    public long runWave(LongSupplier wave) {
        this.caller = Thread.currentThread();
        this.active = true;
        boolean completed = false;
        try {
            long result = wave.getAsLong();
            completed = true;
            return result;
        } finally {
            this.active = false;
            try {
                // After a failed wave, the leftovers apply inline: a second wave could hide the first failure.
                this.parallelPushDrains += this.impulses.drain(
                        Interactions::applyInline, this::applyOwned, completed ? this::runDrainWave : null);
            } finally {
                this.caller = null;
            }
            this.warnAboutTimeouts();
            this.logCounts();
        }
    }

    /**
     * Applies pushes whose target had already ticked in the wave, or does not tick in it. The target was listed by the
     * thread that first filled its inbox; one that consumed it in its tick has an empty inbox by now, and removed
     * entities keep theirs unapplied.
     */
    private static void applyInline(Entity target) {
        if (!target.isRemoved()) {
            applyImpulse(target);
        }
    }

    /**
     * {@link #applyInline} as a task of a second wave, when there are many. The target is owned as in its own tick, so
     * a push whose override writes elsewhere still takes the usual scopes.
     */
    private void applyOwned(Entity target) {
        if (target.isRemoved() || ((InteractionAccess) target).vanadium$impulse().isEmpty()) {
            return;
        }

        Context context = this.context();
        this.own(context, target);
        try {
            this.followRoot(context);
            applyImpulse(target);
        } finally {
            this.disown(context);
        }
    }

    private void runDrainWave(List<Runnable> tasks) {
        this.active = true;
        try {
            this.pool.runWave(tasks);
        } finally {
            this.active = false;
        }
    }

    private static void applyImpulse(Entity entity) {
        ((InteractionAccess) entity).vanadium$impulse().drain(entity, (target, x, y, z, sync) -> {
            if (sync) {
                target.push(x, y, z);
            } else {
                ((InteractionAccess) target).vanadium$pushQuietly(x, y, z);
            }
        });
    }

    /**
     * Runs one entity's wave task as the owner of its vehicle tree. Nothing ticks twice at once: who has been pulled
     * off a vehicle while that ticked it ({@link #beginPassenger}) finishes that tick only.
     */
    public void tick(Entity entity, Consumer<Entity> body) {
        Context context = this.context();
        if (context == null || !this.active) {
            body.accept(entity);
            return;
        }

        InteractionAccess access = (InteractionAccess) entity;
        this.own(context, entity);
        try {
            this.followRoot(context);
            if (access.vanadium$isTicking()) {
                return;
            }

            access.vanadium$setTicking(true);
            try {
                applyImpulse(entity);
                body.accept(entity);
                if (access.vanadium$failedTicks() != 0) {
                    access.vanadium$setFailedTicks(0);
                }
            } catch (Exception e) {
                if (!this.survives(entity, e)) {
                    throw e;
                }
            } finally {
                access.vanadium$setTicking(false);
            }
        } finally {
            this.disown(context);
        }
    }

    /**
     * From here to {@link #disown} the thread is the owner of {@code entity}'s vehicle tree. It may have got on or off
     * a vehicle while this thread waited, so the caller has to {@link #followRoot} before anything else.
     */
    private void own(Context context, Entity entity) {
        Entity root = entity.getRootVehicle();
        this.locks.beginOwn(context, lock(root));
        context.self = entity;
        context.root = root;
    }

    private void disown(Context context) {
        this.locks.endOwn(context);
        context.self = null;
        context.root = null;
    }

    /**
     * An entity tick that throws normally stops the server. Ticks that overlap can fail in ways a serial tick cannot (a
     * value another tick removed between a check and its use), and such a failure does not repeat. With
     * {@code skipFailedEntityTicks} the rest of that entity's tick is skipped and logged; an entity that fails
     * {@link #MAX_FAILED_TICKS} ticks in a row has a real bug and stops the server as usual.
     */
    private boolean survives(Entity entity, Exception failure) {
        InteractionAccess access = (InteractionAccess) entity;
        int failed = access.vanadium$failedTicks() + 1;
        if (!Vanadium.config().skipFailedEntityTicks || failed >= MAX_FAILED_TICKS) {
            return false;
        }

        access.vanadium$setFailedTicks(failed);
        this.skippedTicks.increment();
        long now = System.nanoTime();
        long last = this.lastSkipWarning.get();
        if ((last == 0 || now - last >= SKIP_WARNING_INTERVAL_NANOS) && this.lastSkipWarning.compareAndSet(last, now)) {
            Vanadium.LOGGER.warn("Skipped the rest of one tick of {} at {} after an error ({} skipped so far); "
                    + "the server stops if it fails {} ticks in a row", entity.getType(), entity.blockPosition(),
                    this.skippedTicks.sum(), MAX_FAILED_TICKS, failure);
        }
        return true;
    }

    /**
     * Before {@code vehicle}'s tick runs that of {@code passenger}, who may leave in the middle of it: until
     * {@link #endPassenger} the thread owns the passenger's vehicle tree. False when the passenger's own tick is not
     * over, because the vehicle has just picked it up: that one goes on, and this one must not run.
     */
    public boolean beginPassenger(Entity vehicle, Entity passenger) {
        Context context = this.context();
        if (context == null || context.self == null) {
            return true;
        }

        context.self = passenger;
        this.followRoot(context);
        InteractionAccess access = (InteractionAccess) passenger;
        if (access.vanadium$isTicking()) {
            context.self = vehicle;
            this.followRoot(context);
            return false;
        }

        access.vanadium$setTicking(true);
        return true;
    }

    public void endPassenger(Entity vehicle, Entity passenger) {
        Context context = this.context();
        if (context == null || context.self == null) {
            return;
        }

        ((InteractionAccess) passenger).vanadium$setTicking(false);
        context.self = vehicle;
        this.followRoot(context);
    }

    /** The entity whose tick runs on this thread, or null. */
    public @Nullable Entity ticking() {
        Context context = this.context();
        return context != null ? context.self : null;
    }

    /** After a change of vehicle, which the ticking entity itself may have made outside a scope. */
    public void followVehicle() {
        Context context = this.context();
        if (context != null) {
            this.followRoot(context);
        }
    }

    /**
     * Has the thread own the vehicle tree that its ticking entity belongs to now. A tick can change that itself, and
     * everybody else can while it is in a scope: a boat picks up the mob that has just hit somebody.
     */
    private void followRoot(Context context) {
        if (context.self == null) {
            return;
        }

        Entity root = context.self.getRootVehicle();
        while (root != context.root) {
            context.root = root;
            this.locks.changeOwn(context, lock(root));
            root = context.self.getRootVehicle();
        }
    }

    /**
     * Before a write to {@code target}: true when the caller must pair it with {@link #exit}, having taken the target's
     * tree exclusively. That is the case for another tick's entity, and for the caller's own tree while it is inside a
     * foreign scope (its lock is released there). False for the caller's own tree otherwise, for what its tick has
     * created, and for threads not ticking an entity.
     */
    public boolean enter(Entity target, Write write) {
        Context context = this.context();
        if (context == null || context.self == null || target == context.self && context.depth == 0) {
            return false;
        }

        Entity targetRoot = target.getRootVehicle();
        if (creator(targetRoot) == context.self) {
            return false;
        }

        OwnerLocks.Lock lock = lock(targetRoot);
        boolean owned = context.depth == 0 ? targetRoot == context.root : lock.isHeldByCurrentThread();
        if (owned) {
            return false;
        }

        if (targetRoot != context.root) {
            this.counts[write.ordinal()].increment();
        }
        this.locks.enterForeign(context, lock);
        if (target.getRootVehicle() == targetRoot) {
            return true;
        }

        // It got on or off a vehicle while this thread waited.
        this.exit();
        return this.enter(target, write);
    }

    /**
     * Before a write to world state that entity ticks share (blocks, explosions, listeners): such writes run one at a
     * time. Pair with {@link #exit} when true.
     */
    public boolean enterShared(Write write) {
        Context context = this.context();
        if (context == null || context.self == null) {
            return false;
        }

        this.counts[write.ordinal()].increment();
        this.locks.enterForeign(context, null);
        return true;
    }

    public void exit() {
        Context context = this.context();
        this.locks.exitForeign(context);
        this.followRoot(context);
    }

    /**
     * Before an operation between the ticking entity and {@code other} that {@code other}'s tick may start in reverse
     * in the same instant (two items merging, two parents breeding, a mob taking an item that is merging): true when
     * the caller now owns both trees and must call {@link #exitPair}. Both sides queue in id order, so the second sees
     * what the first did; the caller rechecks the operation's condition inside.
     */
    public boolean enterPair(Entity other, Write write) {
        Context context = this.context();
        if (context == null || context.self == null) {
            return false;
        }

        this.followRoot(context);
        Entity root = context.root;
        Entity otherRoot = other.getRootVehicle();
        if (otherRoot == root || creator(otherRoot) == context.self) {
            return false;
        }

        this.counts[write.ordinal()].increment();
        if (root.getId() < otherRoot.getId()) {
            this.locks.enterPair(context, lock(root), lock(otherRoot));
        } else {
            this.locks.enterPair(context, lock(otherRoot), lock(root));
        }
        if (other.getRootVehicle() == otherRoot && context.self.getRootVehicle() == root) {
            return true;
        }

        this.exitPair();
        return this.enterPair(other, write);
    }

    public void exitPair() {
        Context context = this.context();
        this.locks.exitForeign(context);
        this.locks.exitForeign(context);
        this.followRoot(context);
    }

    /**
     * A push on {@code target} from another entity's tick: true when it was added to the target's inbox instead of
     * being applied. The target applies it at the start of its own tick, or {@link #runWave} does after the wave.
     *
     * @param sync whether clients hear of it at once ({@link InteractionAccess#vanadium$pushQuietly})
     */
    public boolean deferPush(Entity target, double x, double y, double z, boolean sync) {
        Context context = this.context();
        if (context == null || context.self == null || target == context.self) {
            return false;
        }

        Entity targetRoot = target.getRootVehicle();
        if (creator(targetRoot) == context.self) {
            return false;
        }
        // Inside a scope that owns the target, or that left the caller's own tree open, apply directly: the caller's
        // remaining writes to it are few and take its lock through setDeltaMovement.
        if (targetRoot == context.root || context.depth > 0 && lock(targetRoot).isHeldByCurrentThread()) {
            return false;
        }

        if (((InteractionAccess) target).vanadium$impulse().add(x, y, z, sync)) {
            context.pushed.add(target);
        }
        this.counts[Write.PUSH.ordinal()].increment();
        return true;
    }

    private static OwnerLocks.Lock lock(Entity root) {
        return ((InteractionAccess) root).vanadium$tickLock();
    }

    private static @Nullable Entity creator(Entity root) {
        return ((InteractionAccess) root).vanadium$creator();
    }

    /**
     * This thread's context: a pool thread keeps its own on the thread object (no thread-local lookup), and the server
     * thread uses {@link #callerContext} while it runs a wave. Other threads have none: their writes take no scope.
     */
    private @Nullable Context context() {
        Thread thread = Thread.currentThread();
        if (!(thread instanceof TickThread worker)) {
            return thread == this.caller ? this.callerContext : null;
        }

        if (worker.context == null) {
            worker.context = new Context(this.impulses.register(worker));
        }
        return (Context) worker.context;
    }

    /** Foreign writes since the last call, by what they changed; for reports and live checks. */
    public Map<Write, Long> takeCounts() {
        Map<Write, Long> taken = new EnumMap<>(Write.class);
        for (Write write : Write.values()) {
            taken.put(write, this.counts[write.ordinal()].sumThenReset());
        }
        return taken;
    }

    /** Writes that ran without their target's lock, because the wait for it was given up ({@link OwnerLocks}). */
    public long unprotectedWrites() {
        return this.locks.timeouts() + this.locks.cycles();
    }

    /** Entity ticks skipped after an error since the server started. */
    public long skippedTicks() {
        return this.skippedTicks.sum();
    }

    /** Parallel rounds of leftover pushes since the server started; for live checks, on the server thread. */
    public long parallelPushDrains() {
        return this.parallelPushDrains;
    }

    private void warnAboutTimeouts() {
        long unreported = this.locks.timeouts() - this.reportedTimeouts;
        if (unreported == 0) {
            return;
        }

        long now = System.nanoTime();
        if (this.lastTimeoutWarning != 0 && now - this.lastTimeoutWarning < TIMEOUT_WARNING_INTERVAL_NANOS) {
            return;
        }

        this.reportedTimeouts += unreported;
        this.lastTimeoutWarning = now;
        Vanadium.LOGGER.warn("{} entity interaction lock(s) timed out and ran unprotected; a lock held around an "
                + "interaction is probably missing from Vanadium's catalogue. Please report this with a thread dump.",
                unreported);
    }

    private void logCounts() {
        if (LOG_EVERY_WAVES > 0 && ++this.waves % LOG_EVERY_WAVES == 0) {
            Vanadium.LOGGER.info("Entity interactions over {} waves: {} cycles={} timeouts={} skipped={}",
                    LOG_EVERY_WAVES, this.takeCounts(), this.locks.cycles(), this.locks.timeouts(),
                    this.skippedTicks());
        }
    }
}
