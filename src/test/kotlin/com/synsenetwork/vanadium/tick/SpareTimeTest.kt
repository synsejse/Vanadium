package com.synsenetwork.vanadium.tick

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpareTimeTest {
    private val spare = SpareTime()
    private val plenty = TimeUnit.SECONDS.toNanos(1)

    /** Adds work of [steps] steps that each take a slice, and returns how many have run. */
    private fun addSlow(steps: Int, add: (SpareTime.Work) -> Unit = spare::add): () -> Int {
        var done = 0
        add {
            if (done == steps) return@add false
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1)
            while (System.nanoTime() < end) Thread.onSpinWait()
            done++
            true
        }
        return { done }
    }

    @Test
    fun aSliceEndsAfterTheStepThatFillsItAndPacketsGetTheirTurn() {
        val done = addSlow(3)
        assertTrue(spare.use(plenty))
        assertEquals(1, done())
        assertTrue(spare.use(plenty))
        assertEquals(2, done())
    }

    @Test
    fun nothingStartsShortlyBeforeTheNextTick() {
        val done = addSlow(1)
        assertFalse(spare.use(TimeUnit.MILLISECONDS.toNanos(1)))
        assertEquals(0, done())
    }

    @Test
    fun aServerWithoutSpareTimeStillFinishesTheWork() {
        val done = addSlow(3)
        var ticks = 0
        while (!spare.isEmpty()) {
            check(++ticks < 10) { "never finished" }
            assertFalse(spare.use(-1))
            spare.waitEnded()
        }
        assertEquals(3, done())
    }

    @Test
    fun aTickThatHadSpareTimeDoesNoMoreWorkWhenItEnds() {
        val done = addSlow(3)
        spare.use(plenty)
        spare.waitEnded()
        assertEquals(1, done())
        spare.waitEnded()
        assertEquals(2, done())
    }

    @Test
    fun whatAPlayerWaitsForGoesFirst() {
        val order = ArrayList<String>()
        for (name in listOf("saving", "more saving")) {
            spare.add {
                order.add(name)
                false
            }
        }
        for (name in listOf("a join", "another join")) {
            spare.addUrgent {
                order.add(name)
                false
            }
        }
        var slices = 0
        while (spare.use(plenty)) check(++slices < 10) { "never finished" }
        assertEquals(listOf("a join", "another join", "saving", "more saving"), order)
        assertTrue(spare.isEmpty())
    }

    @Test
    fun whatAPlayerWaitsForSharesTheTimeWithEndlessChunkTasks() {
        val done = addSlow(50, spare::addUrgent)
        var chunks = 0L
        while (!spare.isEmpty()) {
            if (spare.takeTurn()) continue
            chunks += 100_000
            spare.chunksWorked(100_000)
            check(chunks < TimeUnit.SECONDS.toNanos(30)) { "never finished" }
        }
        assertEquals(50, done())
        // At least as much as the 50 ms of the steps but the last, however long the machine paused them.
        assertTrue(chunks >= TimeUnit.MILLISECONDS.toNanos(49), "chunk tasks had only $chunks ns")
    }

    @Test
    fun chunkTasksLeaveNoDebtWhileNobodyWaits() {
        spare.chunksWorked(TimeUnit.SECONDS.toNanos(5))
        val done = addSlow(2, spare::addUrgent)
        assertTrue(spare.takeTurn())
        assertFalse(spare.takeTurn())
        assertEquals(1, done())
    }

    @Test
    fun workThatCanWaitLeavesTheTimeToChunkTasks() {
        val done = addSlow(1)
        assertFalse(spare.takeTurn())
        assertEquals(0, done())
    }

    @Test
    fun workRunsInTheOrderItWasAddedAndMayAddMore() {
        val order = ArrayList<String>()
        spare.add {
            order.add("first")
            spare.add {
                order.add("added by the first")
                false
            }
            false
        }
        spare.add {
            order.add("second")
            false
        }
        var slices = 0
        while (spare.use(plenty)) check(++slices < 10) { "never finished" }
        assertEquals(listOf("first", "second", "added by the first"), order)
        assertFalse(spare.use(plenty))
    }

    @Test
    fun aStepThatFailsDoesNotRunAgain() {
        var runs = 0
        spare.addUrgent {
            runs++
            error("a failing step")
        }
        val done = addSlow(1)
        assertFailsWith<IllegalStateException> { spare.use(plenty) }
        spare.use(plenty)
        assertEquals(1, runs)
        assertEquals(1, done())
    }

    /** A step may read something that the server waits for, and works on other things meanwhile. */
    @Test
    fun aStepThatWaitsDoesNotRunInsideItself() {
        val order = ArrayList<String>()
        var running = false
        spare.add {
            check(!running) { "it runs inside itself" }
            running = true
            order.add("begins to wait")
            while (spare.use(plenty)) check(order.size < 10) { "never finished" }
            order.add("goes on")
            running = false
            false
        }
        spare.add {
            order.add("other work")
            false
        }
        spare.use(plenty)
        assertEquals(listOf("begins to wait", "other work", "goes on"), order)
        assertTrue(spare.isEmpty())
    }

    @Test
    fun aStoppingServerDropsWhatIsLeftAndWhateverComesLater() {
        val saving = addSlow(3)
        val joining = addSlow(3, spare::addUrgent)
        spare.use(plenty)
        spare.stop()
        assertTrue(spare.isEmpty())
        val late = addSlow(1)
        val lateUrgent = addSlow(1, spare::addUrgent)
        assertFalse(spare.use(plenty))
        assertFalse(spare.takeTurn())
        spare.waitEnded()
        assertEquals(listOf(0, 1, 0, 0), listOf(saving(), joining(), late(), lateUrgent()))
    }
}
