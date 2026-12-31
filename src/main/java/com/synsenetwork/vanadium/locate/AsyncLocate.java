package com.synsenetwork.vanadium.locate;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.tick.TickAttempt;

import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Searches the world in the background ({@code asyncLocate}): for structures, biomes and points of interest, as
 * {@code /locate}, an Eye of Ender, an explorer map or a dolphin need them. Vanilla searches on the server thread, and
 * everybody waits.
 *
 * <p>It owns the threads. A chunk that a search needs is requested by the server thread, which does not wait for it
 * ({@code ParallelChunkCache.getChunk}).
 */
public final class AsyncLocate {
    private static final int MAX_THREADS = 4;
    private static final long KEEP_ALIVE_SECONDS = 60;
    private static final long STOP_WAIT_SECONDS = 5;

    /** One of the threads. The chunk cache tells them from others by this type. */
    public static final class SearchThread extends Thread {
        private SearchThread(Runnable task, String name) {
            super(task, name);
            this.setDaemon(true);
        }
    }

    private final Executor serverThread;
    private final BooleanSupplier hasServerStopped;
    private final ThreadPoolExecutor pool;
    private final AtomicInteger threads = new AtomicInteger();
    private volatile boolean stopped;

    /**
     * @param serverThread runs what the searches return: the {@code MinecraftServer}
     * @param hasServerStopped whether it ticks no more; it would run them on the search's thread then
     * @param workers how many workers the ticks have; searches get a quarter as many threads
     */
    public AsyncLocate(Executor serverThread, BooleanSupplier hasServerStopped, int workers) {
        int size = Math.clamp(workers / 4, 1, MAX_THREADS);
        this.serverThread = serverThread;
        this.hasServerStopped = hasServerStopped;
        this.pool = new ThreadPoolExecutor(size, size, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                task -> new SearchThread(task, "Vanadium-Async-" + this.threads.incrementAndGet()),
                new ThreadPoolExecutor.DiscardPolicy());
        this.pool.allowCoreThreadTimeOut(true);
    }

    /**
     * What a {@link TickAttempt} searches for is always searched here: it would start over at every chunk it lacks.
     */
    public boolean isEnabled() {
        return Vanadium.config().enabled && (Vanadium.config().asyncLocate || TickAttempt.isRunning())
                && !this.isStopped();
    }

    /** Any thread. Once this is true, searches end without a result. */
    public boolean isStopped() {
        return this.stopped || this.hasServerStopped.getAsBoolean();
    }

    /**
     * Runs {@code search} in the background and {@code arrive} with what it returned on the server thread. Nothing
     * comes of it if the server stops meanwhile, and one that fails is logged.
     *
     * @param label what is searched, for the log
     */
    public <T> void locate(String label, Callable<T> search, Consumer<T> arrive) {
        this.pool.execute(() -> {
            if (this.isStopped()) {
                return;
            }

            long start = System.nanoTime();
            T found;
            try {
                found = search.call();
            } catch (Throwable failure) {
                // One that is interrupted, or finds that the server stops, may throw anything.
                if (!this.isStopped()) {
                    Vanadium.LOGGER.warn("Async locate ({}) failed", label, failure);
                }
                return;
            }

            Vanadium.LOGGER.info("Async locate ({}) took {} ms on {}", label,
                    String.format(Locale.ROOT, "%.1f", (System.nanoTime() - start) / 1e6),
                    Thread.currentThread().getName());
            this.serverThread.execute(() -> {
                if (!this.isStopped()) {
                    arrive.accept(found);
                }
            });
        });
    }

    /**
     * Ends all searches: called when the server is about to stop, before it saves its chunks, and again once it has
     * stopped.
     */
    public void stop() {
        if (this.stopped) {
            return;
        }

        this.stopped = true;
        this.pool.shutdownNow();
        try {
            if (!this.pool.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Vanadium.LOGGER.warn("A search in the background did not end within {} s", STOP_WAIT_SECONDS);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
