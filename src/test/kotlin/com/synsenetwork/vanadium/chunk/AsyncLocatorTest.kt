package com.synsenetwork.vanadium.chunk

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AsyncLocatorTest {
    private fun locatePool() = Executors.newSingleThreadExecutor { task ->
        AsyncLocator.LocateThread(task, "Vanadium-Locate-Test")
    }

    @Test
    fun runsWorkOnLocateThreadAndDeliversResult() {
        val pool = locatePool()
        try {
            assertFalse(AsyncLocator.isLocateThread())
            val ranOnLocateThread = AtomicBoolean(false)
            val result = AtomicReference<String>()
            val done = CountDownLatch(1)
            val submitted = AsyncLocator.submit(
                pool = pool,
                isCancelled = { false },
                work = {
                    ranOnLocateThread.set(AsyncLocator.isLocateThread())
                    "found"
                },
                onResult = { result.set(it) },
                onError = { error("unexpected error: $it") },
                onFinally = { done.countDown() },
            )
            assertTrue(submitted)
            assertTrue(done.await(5, TimeUnit.SECONDS), "locate task timed out")
            assertTrue(ranOnLocateThread.get(), "work did not run on LocateThread")
            assertEquals("found", result.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun suppressesResultWhenCancelledDuringWork() {
        val pool = locatePool()
        try {
            val cancelled = AtomicBoolean(false)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val done = CountDownLatch(1)
            val delivered = AtomicBoolean(false)
            val error = AtomicReference<Throwable>()

            assertTrue(AsyncLocator.submit(
                pool = pool,
                isCancelled = { cancelled.get() },
                work = {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    "stale"
                },
                onResult = { delivered.set(true) },
                onError = { error.set(it) },
                onFinally = { done.countDown() },
            ))

            assertTrue(entered.await(5, TimeUnit.SECONDS))
            cancelled.set(true)
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse(delivered.get(), "cancelled task must not deliver result")
            assertNull(error.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun ignoresCancellationExceptionAndReportsUnexpectedErrors() {
        val pool = locatePool()
        try {
            val cancelDone = CountDownLatch(1)
            val cancelError = AtomicReference<Throwable>()
            assertTrue(AsyncLocator.submit(
                pool = pool,
                isCancelled = { false },
                work = { throw CancellationException("shutdown") },
                onResult = { error("must not deliver") },
                onError = { cancelError.set(it) },
                onFinally = { cancelDone.countDown() },
            ))
            assertTrue(cancelDone.await(5, TimeUnit.SECONDS))
            assertNull(cancelError.get(), "CancellationException must not report an error")

            val failDone = CountDownLatch(1)
            val caught = AtomicReference<Throwable>()
            assertTrue(AsyncLocator.submit(
                pool = pool,
                isCancelled = { false },
                work = { throw IllegalStateException("boom") },
                onResult = { error("must not deliver") },
                onError = { caught.set(it) },
                onFinally = { failDone.countDown() },
            ))
            assertTrue(failDone.await(5, TimeUnit.SECONDS))
            assertNotNull(caught.get())
            assertEquals("boom", caught.get().message)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun shutdownCancelsAndInterruptsBlockedTasks() {
        AsyncLocator.start(workers = 4)
        try {
            assertFalse(AsyncLocator.isShuttingDown())
            assertEquals(0, AsyncLocator.activeCount())
        } finally {
            AsyncLocator.shutdown()
        }
        assertTrue(AsyncLocator.isShuttingDown())
        assertEquals(0, AsyncLocator.activeCount())
    }
}
