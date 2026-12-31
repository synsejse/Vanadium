package com.synsenetwork.vanadium.io;

import com.synsenetwork.vanadium.Vanadium;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Writes files in the background, each one's saves in the order in which they were queued. Whoever reads a file
 * {@link #await}s them first. It owns the threads. Any thread; paths have to be normalized.
 *
 * <p>Apart from {@link AsyncPlayerIo} so that this can be tested without a server.
 */
final class FileWrites implements AutoCloseable {
    private static final int THREADS = 2;
    private static final long KEEP_ALIVE_SECONDS = 60;

    /** Writes one file. */
    @FunctionalInterface
    interface Write {
        void run() throws IOException;
    }

    private final ThreadPoolExecutor pool;

    /** The last write that is queued for each file. */
    private final ConcurrentHashMap<Path, CompletableFuture<Void>> pending = new ConcurrentHashMap<>();

    FileWrites() {
        // Whoever still saves something once the threads end writes it.
        this.pool = new ThreadPoolExecutor(THREADS, THREADS, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), Thread.ofPlatform().daemon().name("Vanadium-PlayerIO-", 1).factory(),
                (write, _) -> write.run());
        this.pool.allowCoreThreadTimeOut(true);
    }

    /**
     * Runs {@code write} once all earlier ones for {@code path} have ended. If it throws, {@code onFailure} is told and
     * the next one runs all the same.
     *
     * @param label what is written, for the log
     */
    CompletableFuture<Void> enqueue(Path path, String label, Write write, Consumer<Throwable> onFailure) {
        Runnable job = () -> {
            long start = System.nanoTime();
            try {
                write.run();
                Vanadium.LOGGER.debug("Async player save ({}) took {} ms on {}", label,
                        String.format(Locale.ROOT, "%.1f", (System.nanoTime() - start) / 1e6),
                        Thread.currentThread().getName());
            } catch (Throwable failure) {
                onFailure.accept(failure);
            }
        };
        CompletableFuture<Void> queued = this.pending.compute(path, (_, last) -> last == null || last.isDone()
                ? CompletableFuture.runAsync(job, this.pool) : last.thenRunAsync(job, this.pool));
        return queued.whenComplete((_, _) -> this.pending.remove(path, queued));
    }

    /** Waits for everything that is queued for {@code path}. */
    void await(Path path) {
        CompletableFuture<Void> last = this.pending.get(path);
        if (last != null) {
            last.join();
        }
    }

    /** Waits for everything that is queued. */
    void drain() {
        CompletableFuture.allOf(this.pending.values().toArray(CompletableFuture[]::new)).join();
    }

    /** Whether nothing is queued, for tests. */
    boolean isEmpty() {
        return this.pending.isEmpty();
    }

    boolean isClosed() {
        return this.pool.isShutdown();
    }

    /** Writes what is queued, however long that takes, and ends the threads. */
    @Override
    public void close() {
        this.pool.shutdown();
        // The pool itself would drop what is queued if this thread has been interrupted.
        this.drain();
        this.pool.close();
    }
}
