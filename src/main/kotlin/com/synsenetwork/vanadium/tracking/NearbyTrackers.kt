package com.synsenetwork.vanadium.tracking

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.mixin.server.level.ServerEntityAccessor
import com.synsenetwork.vanadium.mixin.server.level.TrackedEntityAccessor
import com.synsenetwork.vanadium.tick.PreparationKind
import com.synsenetwork.vanadium.tick.Stage
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.objects.Reference2LongLinkedOpenHashMap
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.ceil
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ChunkMap.TrackedEntity
import net.minecraft.server.level.DistanceManager
import net.minecraft.server.level.ServerEntity
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.phys.Vec3

/**
 * Inverted entity-tracking index, replacing the O(entities x players) scans in vanilla's tracking tick.
 * Algorithm derived from VMP-fabric's NearbyEntityTracking (MIT, Copyright (c) ishland), restructured
 * for Vanadium's wave model. The caller maintains the index; independent player diffs prepare actions,
 * then one task per tracker runs in a flat TRACKING wave (every task owns its unique tracker and
 * `ServerEntity`, so no region isolation is needed).
 *
 * Each tracker is indexed onto an [AreaMap] square of its own track distance, so "which trackers must
 * consider player P" is one lookup. Freshly loaded trackers spend [STAGING_TICKS] in a brute-force
 * staging queue first: short-lived entities (items, arrows, XP) usually die before ever paying the
 * paint/erase churn. Trackers with no player in range are not ticked; the first watcher triggers a
 * forced full resync (see [forceResync]).
 *
 * Non-player [add]/[remove] calls from parallel entity/spawning waves push onto a lock-free [pending]
 * queue drained on the server thread at the start of [tick] (and before any player join/leave), avoiding
 * shared monitor contention and `AreaMap` churn during waves.
 */
class NearbyTrackers {
    private val areaMap = AreaMap<TrackedEntity>()

    /** Each player's known trackers and reusable action row. */
    private val playerDiffs = Reference2ObjectOpenHashMap<ServerPlayer, PlayerDiff>()
    private val trackingTasks = Reference2ObjectOpenHashMap<TrackedEntity, TrackingTask>()

    /** Last observed position identity per player; a fresh key counts as moved. */
    private val previousPlayerPositions = Reference2ObjectOpenHashMap<ServerPlayer, Vec3>()

    /** Every task in slot order; rebuilt on the server thread after membership changes. */
    private val ordered = ArrayList<TrackingTask>()
    private val moveScans = ArrayList<MoveScan>()
    private var membershipChanged = false

    /** Reusable flat-wave task list filled during [tick] and cleared after the wave. */
    private val waveTasks = ArrayList<Runnable>()

    /** Per-slot stamp marking tasks already enqueued in the current [diffPlayers] pass. */
    private var enqueuedStamp = IntArray(0)
    private var enqueueStamp = 0

    /** Staged trackers in arrival order, with the tick they were added. */
    private val staging = Reference2LongLinkedOpenHashMap<TrackedEntity>()
    private var tick = 0L

    /**
     * Lock-free FIFO of non-player membership updates queued during waves: a [TrackedEntity] means add,
     * a [Removal] means remove. Drained on the server thread before [tick] and before any player add/remove.
     */
    private val pending = ConcurrentLinkedQueue<Any>()

    private class Removal(val tracker: TrackedEntity)

    /**
     * Registers a freshly loaded tracker and runs the initial visibility pass (the same per-player scan
     * vanilla's addEntity does). Called from addEntity in both config modes.
     */
    fun add(tracker: TrackedEntity, players: List<ServerPlayer>) {
        if (tracker.entity is ServerPlayer || !Vanadium.config.enabled || !Vanadium.config.parallelTracking) {
            synchronized(this) {
                drainPending()
                applyAdd(tracker)
            }
        } else {
            pending.add(tracker)
        }
        for (i in 0 until players.size) tracker.updatePlayer(players[i])
    }

    /** Unregisters a tracker; the caller still runs vanilla's removal broadcast afterwards. */
    fun remove(tracker: TrackedEntity) {
        if (tracker.entity is ServerPlayer || !Vanadium.config.enabled || !Vanadium.config.parallelTracking) {
            synchronized(this) {
                drainPending()
                applyRemove(tracker)
            }
        } else {
            pending.add(Removal(tracker))
        }
    }

    private fun drainPending() {
        while (true) {
            val op = pending.poll() ?: break
            if (op is Removal) {
                applyRemove(op.tracker)
            } else {
                applyAdd(op as TrackedEntity)
            }
        }
    }

    private fun applyAdd(tracker: TrackedEntity) {
        val player = tracker.entity as? ServerPlayer
        if (player != null) playerDiffs[player] = PlayerDiff(player)
        trackingTasks[tracker] = TrackingTask(tracker)
        membershipChanged = true
        staging.put(tracker, tick)
    }

    private fun applyRemove(tracker: TrackedEntity) {
        val player = tracker.entity as? ServerPlayer
        if (player != null) removePlayer(player)
        staging.removeLong(tracker)
        val task = trackingTasks.remove(tracker)
        if (task != null) {
            membershipChanged = true
            if (task.indexedChunk != NOT_INDEXED) {
                task.indexedChunk = NOT_INDEXED
                areaMap.remove(tracker)
            }
        }
        for (diff in playerDiffs.values) diff.known.remove(tracker)
    }

    private fun removePlayer(player: ServerPlayer) {
        for (tracker in staging.keys) tracker.removePlayer(player)
        previousPlayerPositions.remove(player)
        val diff = playerDiffs.remove(player) ?: return
        for (tracker in diff.known) tracker.removePlayer(player)
    }

    /**
     * Maintains the tracking index, runs independent player diffs, and dispatches per-tracker callbacks
     * as one flat TRACKING wave. The caller calls `scheduler.begin(Stage.TRACKING)` before this method.
     */
    @Synchronized
    fun tick(players: List<ServerPlayer>, tickets: DistanceManager) {
        drainPending()
        tick++
        if (membershipChanged) rebuildOrder()
        // Moves matter only to players' diffs. Without players the scan is skipped: moves are detected by
        // position identity against the last scan, so the first scan after a player joins catches up on all
        // of them (and repaints) before the first diff, and the first watcher of a tracker resyncs its entry.
        val scanned = players.isNotEmpty()
        if (scanned) detectMoves()
        migrateStaging()
        waveTasks.clear()
        try {
            tickStaging(players, tickets, scanned)
            diffPlayers(players, tickets)
            for (player in players) previousPlayerPositions[player] = player.position()
            Vanadium.scheduler.runFlat(Stage.TRACKING, waveTasks)
        } finally {
            waveTasks.clear()
        }
    }

    /** Assigns stable slots and move-scan ranges; no membership change can occur during [tick]. */
    private fun rebuildOrder() {
        membershipChanged = false
        ordered.clear()
        ordered.addAll(trackingTasks.values)
        for (slot in 0 until ordered.size) ordered[slot].slot = slot
        // Slots shifted: zero previously written bytes so stale dirty indices never alias reassigned slots.
        for (diff in playerDiffs.values) diff.clearActions()
        moveScans.clear()
        for (start in ordered.indices step TRACKERS_PER_JOB) {
            moveScans.add(MoveScan(start, minOf(ordered.size, start + TRACKERS_PER_JOB)))
        }
    }

    /**
     * Records which trackers moved since last tick, then repaints chunk-crossers. Each tracker's scan
     * writes only its own task fields, so large populations scan in parallel; only the caller updates
     * the area map.
     */
    private fun detectMoves() {
        if (ordered.size < MIN_PARALLEL_TRACKERS || moveScans.size < 2) {
            for (i in 0 until moveScans.size) moveScans[i].run()
        } else {
            Vanadium.scheduler.prepare(PreparationKind.TRACKING_MOVES, moveScans)
        }
        // Only chunk-crossers, in slot order as before; each scan listed its own.
        for (scan in moveScans) {
            val repaints = scan.repaints
            for (j in 0 until repaints.size) {
                val task = ordered[repaints.getInt(j)]
                task.repaint = false
                val chunk = task.tracker.entity.chunkPosition()
                areaMap.update(task.tracker, chunk.x(), chunk.z(), task.tracker.radius)
                task.indexedChunk = task.chunk
            }
        }
    }

    /** One contiguous slice of trackers; independent of every other slice. */
    private inner class MoveScan(private val start: Int, private val end: Int) : Runnable {
        /** Slots in this slice that crossed a chunk while indexed, ascending. */
        val repaints = IntArrayList()

        override fun run() {
            repaints.clear()
            for (i in start until end) {
                val task = ordered[i]
                val entity = task.tracker.entity
                val position = entity.position()
                task.moved = position !== task.previousPosition
                if (!task.moved) continue
                task.previousPosition = position
                val chunk = entity.chunkPosition().pack()
                task.chunk = chunk
                task.repaint = task.indexedChunk != NOT_INDEXED && chunk != task.indexedChunk
                if (task.repaint) repaints.add(i)
                // Vanilla's own tracking loop reads this; keep it current without allocating per move.
                val access = task.tracker.access
                val section = access.`vanadium$trackedSection`()
                val sx = SectionPos.blockToSectionCoord(entity.blockX)
                val sy = SectionPos.blockToSectionCoord(entity.blockY)
                val sz = SectionPos.blockToSectionCoord(entity.blockZ)
                if (section == null || section.x() != sx || section.y() != sy || section.z() != sz) {
                    access.`vanadium$setTrackedSection`(SectionPos.of(sx, sy, sz))
                }
            }
        }
    }

    /** Moves surviving trackers into the area map in arrival order, after their staging window. */
    private fun migrateStaging() {
        while (!staging.isEmpty()) {
            val tracker = staging.firstKey()
            if (tick - staging.getLong(tracker) <= STAGING_TICKS) break
            staging.removeFirstLong()
            val chunk = tracker.entity.chunkPosition()
            areaMap.add(tracker, chunk.x(), chunk.z(), tracker.radius)
            val task = checkNotNull(trackingTasks[tracker]) { "staged tracker without a task" }
            task.indexedChunk = chunk.pack()
        }
    }

    /**
     * Staged trackers update their status against every player on every tick. Without this tick's scan,
     * a staged tracker counts as moved while its position differs from the last scanned one.
     */
    private fun tickStaging(players: List<ServerPlayer>, tickets: DistanceManager, scanned: Boolean) {
        for (tracker in staging.keys) {
            val entity = tracker.entity
            val task = checkNotNull(trackingTasks[tracker]) { "staged tracker without a task" }
            val moved = if (scanned) task.moved else entity.position() !== task.previousPosition
            val shouldTick = moved || entity.needsSync || tickets.inEntityTickingRange(entity.chunkPosition().pack())
            task.stagedPlayers = players
            task.stagedSend = shouldTick
            waveTasks.add(task)
        }
    }

    /** Diffs each player's in-range tracker set against what they knew last tick. */
    private fun diffPlayers(players: List<ServerPlayer>, tickets: DistanceManager) {
        if (players.isEmpty()) return
        val diffs = ArrayList<PlayerDiff>(players.size)
        for (player in players) {
            val diff = playerDiffs[player] ?: continue
            diff.current = areaMap.objectsAt(player.chunkPosition().pack())
            diff.playerMoved = previousPlayerPositions[player] !== player.position()
            diff.tickets = tickets
            if (diff.actions.size < ordered.size) {
                diff.actions = ByteArray(maxOf(ordered.size, diff.actions.size * 2))
                diff.dirtySlots.clear()
            }
            diffs.add(diff)
        }
        // tick() excludes membership/index changes. Each job owns exactly one player's known set; workers
        // write separate action arrays and never invoke tracking callbacks. Slots are assigned on the
        // caller and remain stable through both preparation and tracking barriers.
        var comparisons = 0L
        for (i in 0 until diffs.size) {
            val diff = diffs[i]
            comparisons += diff.known.size + diff.current.size
        }
        if (diffs.size < 2 || comparisons < MIN_PARALLEL_COMPARISONS) {
            for (i in 0 until diffs.size) diffs[i].run()
        } else {
            Vanadium.scheduler.prepare(PreparationKind.TRACKING_DIFFS, diffs)
        }
        if (enqueuedStamp.size < ordered.size) {
            enqueuedStamp = IntArray(maxOf(ordered.size, enqueuedStamp.size * 2))
        }
        var stamp = ++enqueueStamp
        if (stamp == 0) {
            enqueuedStamp.fill(0)
            stamp = 1
            enqueueStamp = 1
        }
        for (i in 0 until diffs.size) {
            val dirty = diffs[i].dirtySlots
            for (j in 0 until dirty.size) {
                val slot = dirty.getInt(j)
                if (enqueuedStamp[slot] != stamp) {
                    enqueuedStamp[slot] = stamp
                    val task = ordered[slot]
                    task.diffs = diffs
                    waveTasks.add(task)
                }
            }
        }
    }

    private inner class PlayerDiff(val player: ServerPlayer) : Runnable {
        val known = ReferenceOpenHashSet<TrackedEntity>()
        var current: Set<TrackedEntity> = emptySet()
        var playerMoved = false
        lateinit var tickets: DistanceManager
        var actions = ByteArray(0)

        /** Slots with a non-zero byte in [actions] from the most recent [run], unique per player. */
        val dirtySlots = IntArrayList()

        fun clearActions() {
            for (i in 0 until dirtySlots.size) actions[dirtySlots.getInt(i)] = 0
            dirtySlots.clear()
        }

        override fun run() {
            clearActions()
            val iterator = known.iterator()
            while (iterator.hasNext()) {
                val tracker = iterator.next()
                if (tracker !in current) {
                    iterator.remove()
                    val task = checkNotNull(trackingTasks[tracker]) { "known tracker without a task" }
                    val slot = task.slot
                    actions[slot] = REMOVE.toByte()
                    dirtySlots.add(slot)
                }
            }
            for (tracker in current) {
                val fresh = known.add(tracker)
                val task = checkNotNull(trackingTasks[tracker]) { "indexed tracker without a task" }
                val entity = tracker.entity
                val send = entity.needsSync || tickets.inEntityTickingRange(entity.chunkPosition().pack())
                val update = fresh || playerMoved || task.moved
                if (send || update) {
                    val slot = task.slot
                    actions[slot] = ((if (send) SEND else 0) or (if (update) UPDATE else 0)).toByte()
                    dirtySlots.add(slot)
                }
            }
        }
    }

    /** Reads the completed player-owned rows (or staged players); one flat-wave task owns all callbacks for this tracker. */
    private class TrackingTask(val tracker: TrackedEntity) : Runnable {
        var slot = 0
        var diffs: List<PlayerDiff>? = null
        var stagedPlayers: List<ServerPlayer>? = null
        var stagedSend = false

        /** Position identity at the previous scan; null counts as moved. */
        var previousPosition: Vec3? = null

        /** Chunk the tracker's area-map square is centered on, or [NOT_INDEXED] while staged. */
        var indexedChunk = NOT_INDEXED
        var chunk = 0L
        var moved = false
        var repaint = false

        override fun run() {
            val players = stagedPlayers
            if (players != null) {
                try {
                    if (stagedSend) tracker.entry.sendChanges()
                    for (i in 0 until players.size) tracker.updatePlayer(players[i])
                } finally {
                    stagedPlayers = null
                    stagedSend = false
                }
                return
            }
            var sent = false
            val diffs = checkNotNull(diffs) { "tracking task enqueued without player diffs" }
            try {
                for (i in 0 until diffs.size) {
                    val diff = diffs[i]
                    val action = diff.actions[slot].toInt()
                    if (action and REMOVE != 0) {
                        tracker.removePlayer(diff.player)
                        continue
                    }
                    if (!sent && action and SEND != 0) {
                        tracker.entry.sendChanges()
                        sent = true
                    }
                    if (action and UPDATE != 0) tracker.updatePlayer(diff.player)
                }
            } finally {
                this.diffs = null
            }
        }
    }

    companion object {
        private const val STAGING_TICKS = 200
        private const val MIN_PARALLEL_COMPARISONS = 1024L

        /**
         * Below this many trackers (two jobs), move detection runs inline on the caller. A scan costs roughly
         * 0.3–0.6 µs per tracker (0.17–0.35 ms for 600 on the Xeon VM). A wave of k jobs wakes only k - 1
         * helpers, the caller claims jobs too, and helpers that wake late find nothing left, so the caller pays
         * a few microseconds per helper plus at most one job's tail: one job of 128 trackers (about 50 µs).
         */
        private const val MIN_PARALLEL_TRACKERS = 256
        private const val TRACKERS_PER_JOB = 128
        private const val NOT_INDEXED = Long.MIN_VALUE
        /** Per-player action flags for one tracker, stored as bytes. */
        private const val REMOVE = 1
        private const val SEND = 2
        private const val UPDATE = 4

        private val TrackedEntity.access: TrackedEntityAccessor get() = this as TrackedEntityAccessor
        private val TrackedEntity.entity: Entity get() = access.`vanadium$entity`()
        private val TrackedEntity.entry: ServerEntity get() = access.`vanadium$entry`()
        private val TrackedEntity.radius: Int get() = ceil(access.`vanadium$maxTrackDistance`() / 16.0).toInt() + 1

        /**
         * Forces the entry's next tick to send a full absolute position/velocity/data sync. Watcher-less
         * trackers are not ticked, so their entry state goes stale; this runs just before the first
         * listener is added (while the listener set is still empty, so nothing is sent) to re-baseline it.
         */
        @JvmStatic
        fun forceResync(entry: ServerEntity) {
            val access = entry as ServerEntityAccessor
            access.`vanadium$entity`().syncPosition = true
            access.`vanadium$setUpdatesWithoutVehicle`(1 shl 16)
            access.`vanadium$entity`().needsSync = true
            entry.sendChanges()
        }
    }
}
