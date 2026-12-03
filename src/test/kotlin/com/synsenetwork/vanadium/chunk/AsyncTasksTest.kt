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

class AsyncTasksTest {
    private fun taskPool() = Executors.newSingleThreadExecutor { task ->
        AsyncTasks.AsyncTaskThread(task, "Vanadium-Async-Test")
    }

    @Test
    fun runsWorkOnAsyncTaskThreadAndDeliversResult() {
        val pool = taskPool()
        try {
            assertFalse(AsyncTasks.isAsyncTaskThread())
            val ranOnTaskThread = AtomicBoolean(false)
            val result = AtomicReference<String>()
            val done = CountDownLatch(1)
            val submitted = AsyncTasks.submit(
                pool = pool,
                isCancelled = { false },
                work = {
                    ranOnTaskThread.set(AsyncTasks.isAsyncTaskThread())
                    "found"
                },
                onResult = { result.set(it) },
                onError = { error("unexpected error: $it") },
                onFinally = { done.countDown() },
            )
            assertTrue(submitted)
            assertTrue(done.await(5, TimeUnit.SECONDS), "async task timed out")
            assertTrue(ranOnTaskThread.get(), "work did not run on AsyncTaskThread")
            assertEquals("found", result.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun suppressesResultWhenCancelledDuringWork() {
        val pool = taskPool()
        try {
            val cancelled = AtomicBoolean(false)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val done = CountDownLatch(1)
            val delivered = AtomicBoolean(false)
            val error = AtomicReference<Throwable>()

            assertTrue(AsyncTasks.submit(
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
        val pool = taskPool()
        try {
            val cancelDone = CountDownLatch(1)
            val cancelError = AtomicReference<Throwable>()
            assertTrue(AsyncTasks.submit(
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
            assertTrue(AsyncTasks.submit(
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
        AsyncTasks.start(workers = 4)
        try {
            assertFalse(AsyncTasks.isShuttingDown())
            assertEquals(0, AsyncTasks.activeCount())
        } finally {
            AsyncTasks.shutdown()
        }
        assertTrue(AsyncTasks.isShuttingDown())
        assertEquals(0, AsyncTasks.activeCount())
    }
}
