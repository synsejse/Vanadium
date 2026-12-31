package com.synsenetwork.vanadium.integration

import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LightChunkGetter
import net.minecraft.world.level.lighting.BlockLightEngine
import net.minecraft.world.level.lighting.BlockLightSectionStorage

/**
 * Light that other threads read while the light engine changes it. A sealed stone box high above the terrain gets a
 * glowstone that moves and is removed, then a hole in its lid that is closed again. Through each change four reader
 * threads read the block and sky light of every interior position, and each value must be the one from before or
 * after the change: the engine publishes a new section-map snapshot per batch while it keeps writing the next one, so
 * a reader must never see a half-written section or a later batch's value. The expected values are vanilla's
 * propagation rules: 15 minus the Manhattan distance to the glowstone, and 15 minus the horizontal distance to the
 * sky column.
 */
internal object LightChecks {
    private const val CHUNK_X = 56
    private const val CHUNK_Z = 56
    /** Outer edge of the cube: a stone shell around a 7x7x7 interior, inside one section. */
    private const val SIZE = 9
    private const val CENTRE = SIZE / 2
    private const val READERS = 4
    private const val SETTLE_TICKS = 100
    private const val WAIT_NANOS = 10_000_000_000L

    private class Light(val block: IntArray, val sky: IntArray)

    private class Transition(val name: String, val before: Light, val after: Light, val change: () -> Unit)

    private class Queue(source: LightChunkGetter) : BlockLightSectionStorage(source) {
        private val engine = BlockLightEngine(source)

        fun map(): Long2ObjectMap<DataLayer> = queuedSections

        fun queue(section: Long, data: DataLayer?) = queueSectionData(section, data)

        fun pass() = markNewInconsistencies(engine)
    }

    /** What waits for its light stays when the queue gets a new map, which it does once most of a lot has left it. */
    fun run(level: ServerLevel) {
        val queue = Queue(level.chunkSource)
        val first = queue.map()
        val layers = LongArray(5_000) { SectionPos.asLong(it % 100 - 50, it % 24 - 4, it / 100) }.associateWith { DataLayer(it.toInt() and 15) }
        for ((section, layer) in layers) queue.queue(section, layer)
        queue.pass()
        check(queue.map() === first) { "a full queue got a new map" }
        val left = layers.entries.drop(4_990)
        for ((section, _) in layers.entries.take(4_990)) queue.queue(section, null)
        queue.queue(left.first().key, left.first().value)
        queue.pass()
        val second = queue.map()
        check(second !== first) { "a queue with 5000 used slots for 10 sections kept its map" }
        check(second.size == left.size && left.all { (section, layer) -> queue.getDataLayerData(section) === layer }) { "sections were lost: $second" }
        queue.queue(left.first().key, left.first().value)
        queue.pass()
        check(queue.map() === second) { "a new map was replaced at once" }
        println("LIGHT_QUEUE_CHECKS_PASSED")
    }

    fun schedule(level: ServerLevel, ticked: TickedChecks) {
        // Box cells 3..11 in x, y and z of one section, so the light changes stay in one section of one chunk.
        val origin = BlockPos(CHUNK_X * 16 + 3, Math.floorDiv(level.maxY - 40, 16) * 16 + 3, CHUNK_Z * 16 + 3)
        val interior = ArrayList<BlockPos>()
        for (x in 1 until SIZE - 1) for (y in 1 until SIZE - 1) for (z in 1 until SIZE - 1) interior.add(origin.offset(x, y, z))
        val lamp = origin.offset(CENTRE, CENTRE, CENTRE)
        val moved = origin.offset(CENTRE + 2, CENTRE + 1, CENTRE - 2)
        val hole = origin.offset(CENTRE, SIZE - 1, CENTRE)
        val dark = IntArray(interior.size)
        val glow = IntArray(interior.size)
        val glowMoved = IntArray(interior.size)
        val skyColumn = IntArray(interior.size)
        for ((i, pos) in interior.withIndex()) {
            glow[i] = 15 - pos.distManhattan(lamp)
            glowMoved[i] = 15 - pos.distManhattan(moved)
            // Full sky light falls straight down the column under the hole, then loses one per sideways step.
            skyColumn[i] = 15 - abs(pos.x - hole.x) - abs(pos.z - hole.z)
        }
        val sealed = Light(dark, dark)
        val lit = Light(glow, dark)
        val litMoved = Light(glowMoved, dark)
        val open = Light(dark, skyColumn)
        val transitions = listOf(
            Transition("glowstone placed", sealed, lit) { level.setBlockAndUpdate(lamp, Blocks.GLOWSTONE.defaultBlockState()) },
            // One batch removes the old light, darkening cells that the new glowstone lights again: a snapshot that
            // a later write reached would show those cells dark, which is neither value.
            Transition("glowstone moved", lit, litMoved) {
                level.setBlockAndUpdate(lamp, Blocks.AIR.defaultBlockState())
                level.setBlockAndUpdate(moved, Blocks.GLOWSTONE.defaultBlockState())
            },
            Transition("glowstone removed", litMoved, sealed) { level.setBlockAndUpdate(moved, Blocks.AIR.defaultBlockState()) },
            Transition("lid opened", sealed, open) { level.setBlockAndUpdate(hole, Blocks.AIR.defaultBlockState()) },
            Transition("lid closed", open, sealed) { level.setBlockAndUpdate(hole, Blocks.STONE.defaultBlockState()) },
        )
        val reads = AtomicLong()

        ticked.then("light: force a chunk and seal a box") {
            check(level.setChunkForced(CHUNK_X, CHUNK_Z, true)) { "could not force light chunk" }
            level.getChunk(CHUNK_X, CHUNK_Z)
            for (x in 0 until SIZE) for (y in 0 until SIZE) for (z in 0 until SIZE) {
                val shell = x == 0 || y == 0 || z == 0 || x == SIZE - 1 || y == SIZE - 1 || z == SIZE - 1
                val state = if (shell) Blocks.STONE.defaultBlockState() else Blocks.AIR.defaultBlockState()
                level.setBlockAndUpdate(origin.offset(x, y, z), state)
            }
        }
        ticked.await("light: sealed box goes dark", SETTLE_TICKS) { matches(level, interior, sealed) }
        for (transition in transitions) {
            var readers: Readers? = null
            ticked.then("light: ${transition.name}") {
                val started = Readers(level, interior, transition.before, transition.after)
                readers = started
                started.start()
                transition.change()
            }
            ticked.await("light: ${transition.name} settles", SETTLE_TICKS) { matches(level, interior, transition.after) }
            ticked.then("light: ${transition.name} read consistently") {
                val finished = checkNotNull(readers) { "no readers for ${transition.name}" }
                finished.finish(transition.name)
                reads.addAndGet(finished.reads.get())
            }
        }
        ticked.then("light: release the chunk") {
            level.setChunkForced(CHUNK_X, CHUNK_Z, false)
            println("LIGHT_CHECKS_PASSED transitions=${transitions.size} positions=${interior.size} reads=${reads.get()}")
        }
    }

    private fun matches(level: ServerLevel, positions: List<BlockPos>, light: Light): Boolean {
        for ((i, pos) in positions.withIndex()) {
            if (level.getBrightness(LightLayer.BLOCK, pos) != light.block[i]) return false
            if (level.getBrightness(LightLayer.SKY, pos) != light.sky[i]) return false
        }
        return true
    }

    /** Threads that read every position until stopped and record the first value that is neither before nor after. */
    private class Readers(
        private val level: ServerLevel,
        private val positions: List<BlockPos>,
        private val before: Light,
        private val after: Light,
    ) {
        private val passes = AtomicIntegerArray(READERS)
        private val failure = AtomicReference<String>()
        @Volatile private var stopped = false
        val reads = AtomicLong()
        private val threads = List(READERS) { index ->
            Thread.ofPlatform().daemon().name("LightChecks-Reader-$index").unstarted { read(index) }
        }

        /** Returns once every reader has read every position at least once, before the change is made. */
        fun start() {
            threads.forEach { it.start() }
            awaitPasses(IntArray(READERS), "first pass")
        }

        /** The light has settled: waits for one more full pass per reader, then stops them and checks what they saw. */
        fun finish(name: String) {
            val settled = IntArray(READERS) { passes.get(it) }
            try {
                awaitPasses(settled, "$name: pass after settling")
            } finally {
                stopped = true
                for (thread in threads) {
                    thread.join(TimeUnit.NANOSECONDS.toMillis(WAIT_NANOS))
                    check(!thread.isAlive) { "${thread.name} did not stop" }
                }
            }
            check(failure.get() == null) { "$name: ${failure.get()}" }
        }

        private fun awaitPasses(after: IntArray, what: String) {
            val deadline = System.nanoTime() + WAIT_NANOS
            for (index in 0 until READERS) {
                while (passes.get(index) <= after[index]) {
                    check(failure.get() == null) { "$what: ${failure.get()}" }
                    check(System.nanoTime() < deadline) { "$what: reader $index made no progress" }
                    Thread.sleep(1)
                }
            }
        }

        private fun read(index: Int) {
            while (!stopped) {
                for ((i, pos) in positions.withIndex()) {
                    // Only one layer changes per transition; each is checked on its own, since the two reads can see
                    // different snapshots.
                    val block = level.getBrightness(LightLayer.BLOCK, pos)
                    val sky = level.getBrightness(LightLayer.SKY, pos)
                    if (block != before.block[i] && block != after.block[i]) {
                        failure.compareAndSet(null, "block light $block at $pos, expected ${before.block[i]} or ${after.block[i]}")
                        return
                    }
                    if (sky != before.sky[i] && sky != after.sky[i]) {
                        failure.compareAndSet(null, "sky light $sky at $pos, expected ${before.sky[i]} or ${after.sky[i]}")
                        return
                    }
                }
                reads.addAndGet(2L * positions.size)
                passes.incrementAndGet(index)
            }
        }
    }
}
