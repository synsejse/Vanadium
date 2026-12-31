package com.synsenetwork.vanadium.navigation

import net.minecraft.world.level.pathfinder.Node
import net.minecraft.world.level.pathfinder.PathType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PathfindingFastPathTest {
    @Test
    fun walkScratchBorrowsReusesAndHandlesReentrancy() {
        val first = WalkScratch.borrow()
        assertTrue(first.isInUse)
        val gen1 = first.generation
        // Reentrant borrow on the same thread gets a distinct unpooled instance.
        val nested = WalkScratch.borrow()
        assertNotSame(first, nested)
        assertFalse(nested.isInUse)
        nested.release()
        assertTrue(first.isInUse, "releasing a nested scratch must not release the outer thread-local scratch")

        first.release()
        assertFalse(first.isInUse)
        val reused = WalkScratch.borrow()
        assertSame(first, reused)
        assertEquals(gen1 + 1, reused.generation)
        reused.release()
    }

    @Test
    fun walkScratchGenerationWrapClearsStamps() {
        val scratch = WalkScratch()
        scratch.floorGenerations[0] = -1
        scratch.typeGenerations[0] = -1
        scratch.nodeGenerations[0] = -1
        scratch.generation = -1
        scratch.forget()
        assertEquals(1, scratch.generation)
        assertEquals(0, scratch.floorGenerations[0])
        assertEquals(0, scratch.typeGenerations[0])
        assertEquals(0, scratch.nodeGenerations[0])
        assertEquals(0, scratch.nodeCount)
    }

    @Test
    fun nodeTableHandlesDuplicatesGrowthAndReset() {
        val scratch = WalkScratch()
        scratch.forget()

        // Insert > 1024 distinct coordinates to exercise open-addressed table growth and pool growth.
        val created = ArrayList<Node>(1500)
        for (i in 0 until 1500) {
            val x = (i % 40) - 20
            val y = 64 + (i / 40) % 4
            val z = (i / 160) - 5
            val node = scratch.node(x, y, z)
            assertEquals(x, node.x)
            assertEquals(y, node.y)
            assertEquals(z, node.z)
            assertSame(node, scratch.node(x, y, z), "lookup must return identical Node for ($x,$y,$z)")
            created.add(node)
        }
        assertEquals(1500, scratch.nodeCount)
        assertTrue(scratch.nodeGenerations.size >= 4096, "table should have doubled past initial 2048")
        // Verify all earlier nodes remain retrievable after rehash.
        for (node in created) {
            assertSame(node, scratch.node(node.x, node.y, node.z))
        }

        // Next generation clears all prior entries in O(1).
        scratch.forget()
        assertEquals(0, scratch.nodeCount)
        // With NodeAccess implemented (test stub), pooled slots reset in place without allocating.
        val resetCount = intArrayOf(0)
        val stub = object : Node(0, 0, 0), NodeAccess {
            var rx = 0; var ry = 0; var rz = 0; var rhash = 0
            override fun `vanadium$reset`(x: Int, y: Int, z: Int, hash: Int) {
                rx = x; ry = y; rz = z; rhash = hash
                this.heapIdx = -1; this.closed = false; this.type = PathType.BLOCKED
                resetCount[0]++
            }
        }
        scratch.pool[0] = stub
        val reused = scratch.node(12, 70, -5)
        assertSame(stub, reused)
        assertEquals(1, resetCount[0])
        assertEquals(12, stub.rx)
        assertEquals(70, stub.ry)
        assertEquals(-5, stub.rz)
        assertEquals(Node.createHash(12, 70, -5), stub.rhash)
    }
}
