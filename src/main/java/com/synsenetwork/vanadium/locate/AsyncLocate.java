package com.synsenetwork.vanadium.locate;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.tick.Attempt;

import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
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

    /** Searches that wait for a thread or run. */
    private final AtomicInteger inFlight = new AtomicInteger();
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
                task -> new SearchThread(task, "Vanadium-Async-" + this.threads.incrementAndGet()));
        this.pool.allowCoreThreadTimeOut(true);
    }

    /** What an {@link Attempt} searches for is always searched here: it would start over at every chunk it lacks. */
    public boolean isEnabled() {
        return Vanadium.config().enabled && (Vanadium.config().asyncLocate || Attempt.isRunning()) && !this.isStopped();
    }

    /** Any thread. Once this is true, searches end without a result. */
    public boolean isStopped() {
        return this.stopped || this.hasServerStopped.getAsBoolean();
    }

    /** How many searches wait for a thread or run, for live checks. */
    public int inFlight() {
        return this.inFlight.get();
    }

    /**
     * Runs {@code search} in the background and {@code arrive} with what it returned on the server thread. Nothing
     * comes of it if the server stops meanwhile, and one that fails is logged.
     *
     * @param label what is searched, for the log
     */
    public <T> void locate(String label, Callable<T> search, Consumer<T> arrive) {
        this.inFlight.incrementAndGet();
        boolean submitted = this.submit(this::isStopped, () -> {
            long start = System.nanoTime();
            T found = search.call();
            Vanadium.LOGGER.info("Async locate ({}) took {} ms on {}", label,
                    String.format(Locale.ROOT, "%.1f", (System.nanoTime() - start) / 1e6),
                    Thread.currentThread().getName());
            return found;
        }, found -> this.serverThread.execute(() -> {
            if (!this.isStopped()) {
                arrive.accept(found);
            }
        }), failure -> Vanadium.LOGGER.warn("Async locate ({}) failed", label, failure),
        this.inFlight::decrementAndGet);
        if (!submitted) {
            this.inFlight.decrementAndGet();
        }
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
        this.inFlight.set(0);
    }

    /**
     * Runs {@code work} on one of the threads and passes on what it returned or threw, but neither once
     * {@code isCancelled}. {@code last} runs in any case. Returns false if it is too late to begin. Apart from
     * {@link #locate} so that this can be tested without a server.
     */
    <T> boolean submit(BooleanSupplier isCancelled, Callable<T> work, Consumer<T> onResult, Consumer<Throwable> onError,
                       Runnable last) {
        if (isCancelled.getAsBoolean()) {
            return false;
        }

        try {
            this.pool.execute(() -> {
                try {
                    if (isCancelled.getAsBoolean()) {
                        return;
                    }

                    T result = work.call();
                    if (!isCancelled.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
                        onResult.accept(result);
                    }
                } catch (CancellationException _) {
                    // The server is stopping.
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } catch (Throwable failure) {
                    if (!isCancelled.getAsBoolean()) {
                        onError.accept(failure);
                    }
                } finally {
                    last.run();
                }
            });
            return true;
        } catch (RejectedExecutionException _) {
            return false;
        }
    }
}
