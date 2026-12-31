package com.synsenetwork.vanadium.chunk

import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap
import java.util.SplittableRandom
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import net.minecraft.world.level.ChunkPos

class PlayerDistancesTest {
    private val players = HashMap<Long, Int>()
    private val levels = ConcurrentLongByteMap().also { it.defaultReturnValue(FAR.toByte()) }
    private var writes = 0
    private var range = RANGE
    private val distances = PlayerDistances(levels, RANGE) { chunk, distance ->
        writes++
        if (distance == FAR) levels.remove(chunk) else levels.put(chunk, distance.toByte())
    }

    private fun enter(x: Int, z: Int) {
        if (players.merge(ChunkPos.pack(x, z), 1, Int::plus) == 1) distances.change(ChunkPos.pack(x, z))
    }

    private fun leave(chunk: Long) {
        if (players.merge(chunk, -1, Int::plus) == 0) {
            players.remove(chunk)
            distances.change(chunk)
        }
    }

    private fun update() = distances.update { it in players }

    private fun expected(): Map<Long, Int> {
        val expected = HashMap<Long, Int>()
        for (chunk in players.keys) for (dx in -range..range) for (dz in -range..range) {
            val at = ChunkPos.pack(ChunkPos.getX(chunk) + dx, ChunkPos.getZ(chunk) + dz)
            expected.merge(at, maxOf(abs(dx), abs(dz)), ::minOf)
        }
        return expected
    }

    private fun check(message: String) {
        val actual = HashMap<Long, Int>()
        levels.forEachEntry { chunk, distance -> actual[chunk] = distance.toInt() }
        assertEquals(expected(), actual, message)
    }

    @Test
    fun wanderingPlayersKeepExactDistances() {
        val random = SplittableRandom(5)
        repeat(2_000) { step ->
            // From nobody to a crowd and back, around the origin, so that coordinates change their sign.
            val coming = if (step / 250 % 2 == 0) 0.65 else 0.35
            repeat(random.nextInt(1, 4)) {
                if (players.isEmpty() || random.nextDouble() < coming) {
                    enter(random.nextInt(-14, 15), random.nextInt(-14, 15))
                } else {
                    leave(players.keys.sorted()[random.nextInt(players.size)])
                }
            }
            update()
            check("after step $step")
        }
        for (chunk in players.keys.toList()) repeat(players.getValue(chunk)) { leave(chunk) }
        update()
        assertTrue(levels.isEmpty())
    }

    @Test
    fun aStepOfALonePlayerWritesNothingTwice() {
        enter(0, 0)
        update()
        assertEquals(AREA, writes)
        writes = 0
        enter(1, 0)
        leave(ChunkPos.pack(0, 0))
        update()
        check("after the step")
        // The column in the middle is as far from the new chunk as from the old one, and a column is new.
        assertTrue(writes <= AREA + SIDE, "$writes writes")
    }

    @Test
    fun aStepWithinACrowdWritesNothing() {
        for (x in -1..2) for (z in -1..1) enter(x, z)
        enter(0, 0)
        update()
        writes = 0
        enter(1, 0)
        leave(ChunkPos.pack(0, 0))
        assertFalse(distances.hasChanges())
        update()
        assertEquals(0, writes)
    }

    @Test
    fun whoComesAndGoesBetweenTwoUpdatesLeavesNoTrace() {
        enter(3, 3)
        leave(ChunkPos.pack(3, 3))
        assertTrue(distances.hasChanges())
        update()
        assertEquals(0, writes)
        assertFalse(distances.hasChanges())
    }

    @Test
    fun theRangeCanChange() {
        enter(0, 0)
        enter(5, 2)
        update()
        // Nothing lies beyond what it was made for.
        for (next in listOf(2, 7, 0, RANGE + 20)) {
            range = minOf(next, RANGE)
            distances.setRange(next)
            check("with range $next")
        }
        enter(-4, 0)
        range = 3
        distances.setRange(3)
        update()
        check("after a change that was still due")
    }

    private companion object {
        const val RANGE = 8
        const val FAR = 10
        const val SIDE = 2 * RANGE + 1
        const val AREA = SIDE * SIDE
    }
}
