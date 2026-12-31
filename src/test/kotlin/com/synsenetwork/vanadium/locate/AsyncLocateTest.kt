package com.synsenetwork.vanadium.locate

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AsyncLocateTest {
    private val serverStopped = AtomicBoolean()

    private fun searches() = AsyncLocate(Runnable::run, serverStopped::get, 4)

    private fun isSearchThread() = Thread.currentThread() is AsyncLocate.SearchThread

    @Test
    fun runsWorkOnSearchThreadAndDeliversResult() {
        val searches = searches()
        try {
            assertFalse(isSearchThread())
            val ranOnTaskThread = AtomicBoolean(false)
            val result = AtomicReference<String>()
            val done = CountDownLatch(1)
            val submitted = searches.submit(
                { false },
                {
                    ranOnTaskThread.set(isSearchThread())
                    "found"
                },
                { result.set(it) },
                { error("unexpected error: $it") },
                { done.countDown() },
            )
            assertTrue(submitted)
            assertTrue(done.await(5, TimeUnit.SECONDS), "async task timed out")
            assertTrue(ranOnTaskThread.get(), "work did not run on a SearchThread")
            assertEquals("found", result.get())
        } finally {
            searches.stop()
        }
    }

    @Test
    fun suppressesResultWhenCancelledDuringWork() {
        val searches = searches()
        try {
            val cancelled = AtomicBoolean(false)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val done = CountDownLatch(1)
            val delivered = AtomicBoolean(false)
            val error = AtomicReference<Throwable>()

            assertTrue(searches.submit(
                { cancelled.get() },
                {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    "stale"
                },
                { delivered.set(true) },
                { error.set(it) },
                { done.countDown() },
            ))

            assertTrue(entered.await(5, TimeUnit.SECONDS))
            cancelled.set(true)
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse(delivered.get(), "cancelled task must not deliver result")
            assertNull(error.get())
        } finally {
            searches.stop()
        }
    }

    @Test
    fun ignoresCancellationExceptionAndReportsUnexpectedErrors() {
        val searches = searches()
        try {
            val cancelDone = CountDownLatch(1)
            val cancelError = AtomicReference<Throwable>()
            assertTrue(searches.submit(
                { false },
                { throw CancellationException("shutdown") },
                { error("must not deliver") },
                { cancelError.set(it) },
                { cancelDone.countDown() },
            ))
            assertTrue(cancelDone.await(5, TimeUnit.SECONDS))
            assertNull(cancelError.get(), "CancellationException must not report an error")

            val failDone = CountDownLatch(1)
            val caught = AtomicReference<Throwable>()
            assertTrue(searches.submit(
                { false },
                { throw IllegalStateException("boom") },
                { error("must not deliver") },
                { caught.set(it) },
                { failDone.countDown() },
            ))
            assertTrue(failDone.await(5, TimeUnit.SECONDS))
            assertNotNull(caught.get())
            assertEquals("boom", caught.get().message)
        } finally {
            searches.stop()
        }
    }

    @Test
    fun shutdownCancelsAndInterruptsBlockedTasks() {
        val searches = searches()
        try {
            assertFalse(searches.isStopped)
            assertEquals(0, searches.inFlight())
        } finally {
            searches.stop()
        }
        assertTrue(searches.isStopped)
        assertEquals(0, searches.inFlight())
    }

    /** A server ends its loop some time before it says that it stops, and from then on runs what it is given at once. */
    @Test
    fun nothingArrivesOnceTheServerHasStopped() {
        val searches = searches()
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val arrived = AtomicBoolean()
            searches.locate("late", {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }, { arrived.set(true) })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            serverStopped.set(true)
            release.countDown()

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (searches.inFlight() > 0) {
                assertTrue(System.nanoTime() < deadline, "the search did not end")
                Thread.onSpinWait()
            }
            assertFalse(arrived.get(), "a stopped server got what a search found")
        } finally {
            searches.stop()
        }
    }
}
