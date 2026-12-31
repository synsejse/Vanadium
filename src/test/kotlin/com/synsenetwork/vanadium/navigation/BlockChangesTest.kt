package com.synsenetwork.vanadium.navigation

import java.util.SplittableRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3

class BlockChangesTest {
    private val random = SplittableRandom(7)

    private fun position(range: Int) = BlockPos(random.nextInt(-range, range), random.nextInt(-64, 320), random.nextInt(-range, range))

    /** Whether the last publication has a change there. */
    private fun BlockChanges.near(point: Vec3, distance: Double): Boolean = nearSince(latest() - 1, point.x, point.y, point.z, distance)

    @Test
    fun oneChangeIsNearExactlyWhenVanillaSaysSo() {
        repeat(20_000) {
            val changes = BlockChanges()
            val pos = position(40)
            changes.note(pos)
            changes.publish()
            val point = Vec3.atCenterOf(pos).add(random.nextDouble(-20.0, 20.0), random.nextDouble(-20.0, 20.0), random.nextDouble(-20.0, 20.0))
            val distance = random.nextInt(1, 32).toDouble()
            assertEquals(pos.closerToCenterThan(point, distance), changes.near(point, distance), "$pos from $point within $distance")
        }
    }

    @Test
    fun ofManyChangesNoneIsMissedAndFarOnesStayFar() {
        repeat(200) {
            val changes = BlockChanges()
            val positions = List(64) { position(64) }
            positions.forEach(changes::note)
            changes.publish()
            repeat(50) {
                val point = Vec3(random.nextDouble(-80.0, 80.0), random.nextDouble(-64.0, 320.0), random.nextDouble(-80.0, 80.0))
                val distance = random.nextInt(1, 32).toDouble()
                if (positions.any { it.closerToCenterThan(point, distance) }) assertTrue(changes.near(point, distance), "missed near $point")
            }
            assertFalse(changes.near(Vec3(500.0, 70.0, 0.0), 64.0))
        }
    }

    @Test
    fun whoLooksLateFindsWhatWasPublishedMeanwhileAndNothingElse() {
        val changes = BlockChanges()
        fun nearSince(seen: Int, pos: BlockPos) = changes.nearSince(seen, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, 1.0)
        val places = List(200) { BlockPos(100 * it - 10_000, 70, -17) }
        for ((i, pos) in places.withIndex()) {
            changes.note(pos)
            assertFalse(nearSince(changes.latest(), pos), "$i was seen before it was published")
            changes.publish()
            // Publications without changes are none: whoever misses them misses nothing.
            repeat(3) { changes.publish() }
            assertEquals(i + 1, changes.latest())
        }
        for (missed in 0..60) {
            val seen = places.size - missed
            for ((i, pos) in places.withIndex()) assertEquals(i >= seen, nearSince(seen, pos), "place $i after $missed missed publications")
        }
        assertTrue(nearSince(0, BlockPos(0, 70, 5_000)), "nobody knows what changed in 200 publications")
    }

    @Test
    fun threadsNotingTheSameSectionsLoseNothing() {
        repeat(50) {
            val changes = BlockChanges()
            val positions = List(4) { List(500) { position(24) } }
            val start = CountDownLatch(1)
            val threads = positions.map { own ->
                thread(isDaemon = true) {
                    start.await()
                    own.forEach(changes::note)
                }
            }
            start.countDown()
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(10)) }
            assertTrue(threads.none { it.isAlive })
            changes.publish()
            for (pos in positions.flatten()) assertTrue(changes.near(Vec3.atCenterOf(pos), 0.1), "lost $pos")
        }
    }
}
