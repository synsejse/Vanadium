package com.synsenetwork.vanadium.tick

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import java.util.function.Supplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AttemptTest {
    private val asked = AtomicInteger()
    private val request = Supplier {
        asked.incrementAndGet()
        CompletableFuture.completedFuture(Unit)
    }

    private fun attempt(work: () -> Unit): NotThere? = Attempt.run(Consumer { work() }, Unit)

    @Test
    fun runsToItsEndWhenNothingIsMissing() {
        var running = false
        assertNull(attempt { running = Attempt.isRunning() })
        assertTrue(running)
        assertFalse(Attempt.isRunning())
    }

    @Test
    fun endsAtTheFirstThingThatIsMissing() {
        var wentOn = false
        val missing = attempt {
            throw Attempt.end(request)
            @Suppress("UNREACHABLE_CODE")
            wentOn = true
        }
        assertSame(request, missing?.request())
        assertFalse(wentOn)
        assertFalse(Attempt.isRunning())
        assertEquals(0, asked.get())
    }

    /** A mod that catches everything must not hide it, nor turn what follows from it into a crash. */
    @Test
    fun endsAlsoWhenSomebodyCatchesTheEnd() {
        assertSame(request, attempt { runCatching { throw Attempt.end(request) } }?.request())
        assertSame(request, attempt {
            runCatching { throw Attempt.end(request) }
            error("nothing there")
        }?.request())
    }

    @Test
    fun failsLikeAnyOtherWork() {
        assertEquals("broken", assertFailsWith<IllegalStateException> { attempt { error("broken") } }.message)
        assertFalse(Attempt.isRunning())
    }

    /** A block update within a tick ends without ending the tick. */
    @Test
    fun anAttemptWithinAnotherEndsAlone() {
        var inner: NotThere? = null
        var goesOn = false
        assertNull(attempt {
            inner = attempt { throw Attempt.end(request) }
            goesOn = Attempt.isRunning()
        })
        assertSame(request, inner?.request())
        assertTrue(goesOn)
    }

    @Test
    fun waitsOnceItIsCommitted() {
        var running = true
        var outer = false
        assertNull(attempt {
            assertNull(attempt {
                Attempt.commit()
                running = Attempt.isRunning()
            })
            outer = Attempt.isRunning()
        })
        assertFalse(running)
        assertTrue(outer)
    }

    @Test
    fun cannotBeCommittedAfterSomethingWasMissing() {
        var committed = false
        assertSame(request, attempt {
            runCatching { throw Attempt.end(request) }
            Attempt.commit()
            committed = true
        }?.request())
        assertFalse(committed)
    }

    @Test
    fun aCommandWithinItWaits() {
        var running = true
        var after = false
        assertNull(attempt {
            Attempt.waiting { running = Attempt.isRunning() }
            runCatching { Attempt.waiting { error("a command fails") } }
            after = Attempt.isRunning()
        })
        assertFalse(running)
        assertTrue(after)
    }

    @Test
    fun aTickAsksForWhatItLacks() {
        assertTrue(Attempt.tick(Consumer<Unit> {}, Unit))
        assertEquals(0, asked.get())
        assertFalse(Attempt.tick(Consumer<Unit> { throw Attempt.end(request) }, Unit))
        assertEquals(1, asked.get())
    }

    /** Only the server thread can load a chunk, and only once the wave is over. */
    @Test
    fun aTickInAWaveAsksAfterIt() {
        val askedOn = AtomicReference<Thread>()
        val askedInWave = AtomicInteger()
        val ended = AtomicInteger()
        val load = Supplier {
            askedOn.set(Thread.currentThread())
            if (CurrentWave.isInWave()) askedInWave.incrementAndGet()
            asked.incrementAndGet()
            CompletableFuture.completedFuture(Unit)
        }
        val both = CyclicBarrier(2)
        val task = Runnable {
            both.await(10, TimeUnit.SECONDS)
            if (!Attempt.tick(Consumer<Unit> { throw Attempt.end(load) }, Unit)) ended.incrementAndGet()
            // Neither thread may have asked before the wave is over.
            both.await(10, TimeUnit.SECONDS)
            askedInWave.addAndGet(asked.get())
        }
        WorkerPool(1).use { it.runWave(listOf(task, task)) }
        assertEquals(2, ended.get())
        assertEquals(2, asked.get())
        assertEquals(0, askedInWave.get())
        assertSame(Thread.currentThread(), askedOn.get())
    }
}
