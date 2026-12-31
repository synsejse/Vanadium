package com.synsenetwork.vanadium.concurrent

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.config.DeveloperProperties
import com.synsenetwork.vanadium.tick.TickThread
import com.synsenetwork.vanadium.tick.WorkerPool
import net.minecraft.world.entity.Entity
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import java.util.function.Consumer
import java.util.function.LongSupplier

/**
 * Ownership of entities while they tick with no spatial separation (the flat entity wave).
 *
 * Every entity tick owns its vehicle tree for the tick ([tick]), whichever that is after the entity has got on or off
 * a vehicle ([followRoot]). Anything it changes on another tree is a
 * foreign write: mixins at the mutation points call [enter] and [exit], which follow [OwnerLocks], so the
 * write waits for the target's own tick and nothing else. Operations two entities start on each other
 * (merging, breeding) own both through [enterPair]. Block changes and other writes to state that
 * entity ticks share call [enterShared] and run one at a time. Pushes, by far the most frequent foreign
 * write in a crowd, never wait: [deferPush] adds them to the target's inbox and the target applies them when
 * it next owns itself, or the wave's end does ([drainImpulses]). Reads of other entities take no lock, as between
 * regions.
 *
 * What a tick creates is its own until it is in the level. A scope would leave the tick's entity open to others while
 * it drops something: a burning shulker box was picked up between losing its contents and disappearing.
 *
 * Mixins open a scope as `boolean scoped = Interactions.active && Interactions.enter(…); try { … } finally
 * { if (scoped) Interactions.exit(); }`. Outside the flat wave [active] is false and every hook is a no-op.
 */
object Interactions {
    /** What a foreign write changed; indexes [counts]. */
    enum class Write { PUSH, VELOCITY, POSITION, REMOVE, DATA, HURT, MEMORY, PAIR, BLOCK, EXPLOSION, EVENT, OTHER }

    /** True on every thread while a flat entity wave runs. */
    @JvmField
    @Volatile
    var active = false

    private val locks = OwnerLocks(TimeUnit.MILLISECONDS.toNanos(DeveloperProperties.integer("vanadium.interactionTimeoutMillis", 100, 1, 60_000)))

    /** The server thread while it runs a wave ([runWave]); it uses [callerContext]. */
    @Volatile
    private var caller: Thread? = null

    /** Targets whose inbox each thread filled first (one entry per empty-to-full change). */
    private val impulses = DeferredQueue<Entity>()
    private val callerContext = Context(impulses.register(null))

    /** The pool of the drain in progress, read by [runDrainWave]; server thread only. */
    private var drainingPool: WorkerPool? = null
    private val applyInline = Consumer<Entity> { if (!it.isRemoved) applyImpulse(it) }
    private val applyOwned = Consumer<Entity>(::applyOwned)
    private val runDrainWave = Consumer<List<Runnable>>(::runDrainWave)
    private val parallelDrains = LongAdder()

    private val counts = Array(Write.entries.size) { LongAdder() }
    private val reportedTimeouts = AtomicLong()
    private val lastTimeoutWarning = AtomicLong()
    private val lastSkipWarning = AtomicLong()
    private val skippedTicks = LongAdder()
    private const val MAX_FAILED_TICKS = 3

    /** Diagnostics: log foreign-write counts every this many waves; 0 disables. */
    private val LOG_EVERY_WAVES = DeveloperProperties.integer("vanadium.interactionLogWaves", 0, 0, 1_000_000)
    private var waves = 0L

    private class Context(val pushed: DeferredQueue.Local<Entity>) : OwnerLocks.Context() {
        /** The entity whose tick runs on this thread, and the vehicle tree the thread owns for it. */
        @JvmField var self: Entity? = null
        @JvmField var root: Entity? = null
    }

    /**
     * Server thread: runs [wave], whose tasks call [tick], then applies pushes nobody consumed before returning,
     * so nothing after the wave reads a velocity without them. Many leftovers apply as a wave on [pool]; null
     * applies them all on the server thread. Returns what [wave] returns.
     */
    fun runWave(wave: LongSupplier, pool: WorkerPool?): Long {
        caller = Thread.currentThread()
        active = true
        var completed = false
        try {
            val result = wave.asLong
            completed = true
            return result
        } finally {
            active = false
            try {
                // After a failed wave, the leftovers apply inline: a second wave could hide the first failure.
                drainImpulses(if (completed) pool else null)
            } finally {
                active = false
                caller = null
            }
            warnAboutTimeouts()
            if (LOG_EVERY_WAVES > 0 && ++waves % LOG_EVERY_WAVES == 0L) {
                Vanadium.LOGGER.info("Entity interactions over {} waves: {} cycles={} timeouts={} skipped={}", LOG_EVERY_WAVES,
                    takeCounts(), cycles, timeouts, skipped)
            }
        }
    }

    /**
     * Runs one entity's wave task as the owner of its vehicle tree. Nothing ticks twice at once: who has been pulled off a
     * vehicle while that ticked it ([beginPassenger]) finishes that tick only.
     */
    @JvmStatic
    fun tick(entity: Entity, body: Consumer<Entity>) {
        val context = context()
        if (context == null || !active) {
            body.accept(entity)
            return
        }
        val access = entity as InteractionAccess
        owning(context, entity) {
            if (access.`vanadium$isTicking`()) return
            access.`vanadium$setTicking`(true)
            try {
                applyImpulse(entity)
                body.accept(entity)
                if (access.`vanadium$failedTicks`() != 0) access.`vanadium$setFailedTicks`(0)
            } catch (e: Exception) {
                survive(entity, e)
            } finally {
                access.`vanadium$setTicking`(false)
            }
        }
    }

    /**
     * Before [vehicle]'s tick runs that of [passenger], who may leave in the middle of it: until [endPassenger] the thread
     * owns the passenger's vehicle tree. False when the passenger's own tick is not over, because the vehicle has just
     * picked it up: that one goes on, and this one must not run.
     */
    @JvmStatic
    fun beginPassenger(vehicle: Entity, passenger: Entity): Boolean {
        val context = context()
        if (context?.self == null) return true
        context.self = passenger
        followRoot(context)
        val access = passenger as InteractionAccess
        if (access.`vanadium$isTicking`()) {
            context.self = vehicle
            followRoot(context)
            return false
        }
        access.`vanadium$setTicking`(true)
        return true
    }

    @JvmStatic
    fun endPassenger(vehicle: Entity, passenger: Entity) {
        val context = context()
        if (context?.self == null) return
        (passenger as InteractionAccess).`vanadium$setTicking`(false)
        context.self = vehicle
        followRoot(context)
    }

    /** The entity whose tick runs on this thread. */
    @JvmStatic
    fun ticking(): Entity? {
        if (!active) return null
        return context()?.self
    }

    /** After a change of vehicle, which the ticking entity itself may have made outside a scope. */
    @JvmStatic
    fun followVehicle() {
        val context = context() ?: return
        followRoot(context)
    }

    /**
     * Has the thread own the vehicle tree that its ticking entity belongs to now. A tick can change that itself, and
     * everybody else can while it is in a scope: a boat picks up the mob that has just hit somebody.
     */
    private fun followRoot(context: Context) {
        val self = context.self ?: return
        while (true) {
            val root = self.rootVehicle
            if (root === context.root) return
            context.root = root
            locks.changeOwn(context, lock(root))
        }
    }

    /**
     * Before a write to [target]: true when the caller must pair it with [exit], having taken the target's
     * tree exclusively. That is the case for another tick's entity, and for the caller's own tree while it
     * is inside a foreign scope (its lock is released there). False for the caller's own tree otherwise, for what
     * its tick has created, and for threads not ticking an entity.
     */
    @JvmStatic
    fun enter(target: Entity, write: Write): Boolean {
        val context = context() ?: return false
        val self = context.self ?: return false
        if (target === self && context.depth == 0) return false
        val targetRoot = target.rootVehicle
        if (creator(targetRoot) === self) return false
        val lock = lock(targetRoot)
        val owned = if (context.depth == 0) targetRoot === context.root else lock.isHeldByCurrentThread
        if (owned) return false
        if (targetRoot !== context.root) counts[write.ordinal].increment()
        locks.enterForeign(context, lock)
        if (target.rootVehicle === targetRoot) return true
        // It got on or off a vehicle while this thread waited.
        exit()
        return enter(target, write)
    }

    /**
     * Before an operation between the ticking entity and [other] that [other]'s tick may start in reverse in
     * the same instant (two items merging, two parents breeding, a mob taking an item that is merging): true
     * when the caller now owns both trees and must call [exitPair]. Both sides queue in id order, so the
     * second sees what the first did; the caller rechecks the operation's condition inside.
     */
    @JvmStatic
    fun enterPair(other: Entity, write: Write): Boolean {
        val context = context() ?: return false
        val self = context.self ?: return false
        followRoot(context)
        val root = checkNotNull(context.root) { "a tick without a vehicle tree" }
        val otherRoot = other.rootVehicle
        if (otherRoot === root || creator(otherRoot) === self) return false
        counts[write.ordinal].increment()
        locks.enterPair(context, lock(otherRoot), root.id < otherRoot.id)
        if (other.rootVehicle === otherRoot && self.rootVehicle === root) return true
        exitPair()
        return enterPair(other, write)
    }

    @JvmStatic
    fun exitPair() {
        val context = checkNotNull(context()) { "exit without a scope" }
        locks.exitForeign(context)
        locks.exitForeign(context)
        followRoot(context)
    }

    /**
     * Before a write to world state that entity ticks share (blocks, explosions, listeners): such writes run
     * one at a time. Pair with [exit] when true.
     */
    @JvmStatic
    fun enterShared(write: Write): Boolean {
        val context = context() ?: return false
        if (context.root == null) return false
        counts[write.ordinal].increment()
        locks.enterForeign(context, null)
        return true
    }

    @JvmStatic
    fun exit() {
        val context = checkNotNull(context()) { "exit without a scope" }
        locks.exitForeign(context)
        followRoot(context)
    }

    /**
     * A push on [target] from another entity's tick: true when it was added to the target's inbox instead of
     * being applied. The target applies it at the start of its own tick, or [runWave] does after the wave.
     * [sync]: whether clients hear of it at once ([pushQuietly]).
     */
    @JvmStatic
    fun deferPush(target: Entity, x: Double, y: Double, z: Double, sync: Boolean): Boolean {
        val context = context() ?: return false
        val root = context.root ?: return false
        if (target === context.self) return false
        val targetRoot = target.rootVehicle
        if (creator(targetRoot) === context.self) return false
        // Inside a scope that owns the target, or that left the caller's own tree open, apply directly: the
        // caller's remaining writes to it are few and take its lock through setDeltaMovement.
        if (targetRoot === root || context.depth > 0 && lock(targetRoot).isHeldByCurrentThread) return false
        val inbox = (target as InteractionAccess).`vanadium$impulse`()
        if (inbox.add(x, y, z, sync)) context.pushed.add(target)
        counts[Write.PUSH.ordinal].increment()
        return true
    }

    /**
     * An entity tick that throws normally stops the server. Ticks that overlap can fail in ways a serial
     * tick cannot (a value another tick removed between a check and its use), and such a failure does not
     * repeat. With `skipFailedEntityTicks` the rest of that entity's tick is skipped and logged; an entity
     * that fails [MAX_FAILED_TICKS] ticks in a row has a real bug and stops the server as usual.
     */
    private fun survive(entity: Entity, failure: Exception) {
        val access = entity as InteractionAccess
        val failed = access.`vanadium$failedTicks`() + 1
        if (!Vanadium.config().skipFailedEntityTicks || failed >= MAX_FAILED_TICKS) throw failure
        access.`vanadium$setFailedTicks`(failed)
        skippedTicks.increment()
        val now = System.nanoTime()
        val last = lastSkipWarning.get()
        if (last == 0L || now - last >= TimeUnit.SECONDS.toNanos(10)) {
            if (lastSkipWarning.compareAndSet(last, now)) {
                Vanadium.LOGGER.warn("Skipped the rest of one tick of {} at {} after an error ({} skipped so far); " +
                    "the server stops if it fails {} ticks in a row", entity.type, entity.blockPosition(),
                    skippedTicks.sum(), MAX_FAILED_TICKS, failure)
            }
        }
    }

    /** Entity ticks skipped after an error since the server started. */
    val skipped: Long get() = skippedTicks.sum()

    /** Runs [block] as the owner of [entity]'s vehicle tree, as [entity]'s own tick does. */
    private inline fun owning(context: Context, entity: Entity, block: () -> Unit) {
        val root = entity.rootVehicle
        locks.beginOwn(context, lock(root))
        context.self = entity
        context.root = root
        try {
            // It may have got on or off a vehicle while this thread waited.
            followRoot(context)
            block()
        } finally {
            locks.endOwn(context)
            context.self = null
            context.root = null
        }
    }

    private fun applyImpulse(entity: Entity) {
        val inbox = (entity as InteractionAccess).`vanadium$impulse`()
        if (inbox.isEmpty()) return
        inbox.drain { x, y, z, sync -> if (sync) entity.push(x, y, z) else pushQuietly(entity, x, y, z) }
    }

    /** Pushes [entity], which the caller owns, without having it sent to clients before its next regular update. */
    private fun pushQuietly(entity: Entity, x: Double, y: Double, z: Double) {
        val synced = entity.needsSync
        entity.push(x, y, z)
        entity.needsSync = synced
    }

    /**
     * The push one body gives another it touches, in every tick they touch. Vanilla has both sent at once, so in a crowd
     * every mob goes to every client 20 times a second instead of at its type's rate (for most, every third tick), which
     * was two thirds of all packets.
     */
    @JvmStatic
    fun pushByContact(target: Entity, x: Double, y: Double, z: Double) {
        if (!active || !deferPush(target, x, y, z, false)) pushQuietly(target, x, y, z)
    }

    /**
     * Applies pushes whose target had already ticked in the wave, or does not tick in it. Each target was listed
     * by the thread that first filled its inbox; one that consumed it in its tick has an empty inbox by now, and
     * removed entities keep theirs unapplied. A few apply here; many apply as a wave in which each
     * target is owned as in its own tick, so a push whose override writes elsewhere still takes the usual scopes.
     */
    private fun drainImpulses(pool: WorkerPool?) {
        drainingPool = pool
        try {
            val rounds = impulses.drain(applyInline, applyOwned, if (pool != null) runDrainWave else null)
            if (rounds > 0) parallelDrains.add(rounds.toLong())
        } finally {
            drainingPool = null
        }
    }

    private fun runDrainWave(slices: List<Runnable>) {
        val pool = checkNotNull(drainingPool) { "drain wave outside a drain" }
        active = true
        try {
            pool.runWave(slices)
        } finally {
            active = false
        }
    }

    private fun applyOwned(entity: Entity) {
        val inbox = (entity as InteractionAccess).`vanadium$impulse`()
        if (entity.isRemoved || inbox.isEmpty()) return
        val context = context()
        if (context == null) {
            applyImpulse(entity)
            return
        }
        owning(context, entity) { applyImpulse(entity) }
    }

    /** Parallel rounds of leftover pushes since the server started; for diagnostics and live checks. */
    val parallelPushDrains: Long get() = parallelDrains.sum()

    private fun lock(root: Entity) = (root as InteractionAccess).`vanadium$tickLock`()

    private fun creator(root: Entity) = (root as InteractionAccess).`vanadium$creator`()

    /**
     * This thread's context: a pool thread keeps its own on the thread object (no thread-local lookup), and the
     * server thread uses [callerContext] while it runs a wave. Other threads have none: their writes take no scope.
     */
    private fun context(): Context? {
        val thread = Thread.currentThread()
        if (thread is TickThread) {
            val context = thread.context
            if (context != null) return context as Context
            val created = Context(impulses.register(thread))
            thread.context = created
            return created
        }
        if (thread === caller) return callerContext
        return null
    }

    /** Foreign writes since the last call, by what they changed; for reports and live checks. */
    fun takeCounts(): Map<Write, Long> = Write.entries.associateWith { counts[it.ordinal].sumThenReset() }

    /** Waits given up after the hard limit; each ran one write unprotected. */
    val timeouts: Long get() = locks.timeouts.get()

    /** Waits given up because two nested writers were waiting for each other. */
    val cycles: Long get() = locks.cycles.get()

    private fun warnAboutTimeouts() {
        val total = locks.timeouts.get()
        if (total == reportedTimeouts.get()) return
        val now = System.nanoTime()
        val last = lastTimeoutWarning.get()
        if (last != 0L && now - last < TimeUnit.SECONDS.toNanos(60) || !lastTimeoutWarning.compareAndSet(last, now)) return
        Vanadium.LOGGER.warn("{} entity interaction lock(s) timed out and ran unprotected; a lock held around an " +
            "interaction is probably missing from Vanadium's catalogue. Please report this with a thread dump.",
            total - reportedTimeouts.getAndSet(total))
    }
}
