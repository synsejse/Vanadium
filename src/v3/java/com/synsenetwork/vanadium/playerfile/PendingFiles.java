package com.synsenetwork.vanadium.playerfile;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Files of one format whose content is in memory: because it isn't on the disk yet, or because a login needs it soon.
 * All others take no memory.
 *
 * <p>Each file is on its own. A save replaces the content that waits to be written, so there are at most two for a
 * file: the newest one and the one that is being written. Whoever reads gets the newest without waiting for a write.
 * Content that could not be written stays, and is tried again after a while, with the file's next save, and when all
 * files are flushed.
 *
 * <p>Any thread. A file's state is immutable and replaced in one step, so nobody holds a lock while another one reads
 * or writes. Two threads that save the same file have to agree on the order themselves.
 *
 * @param <T> the content, which nobody changes once it is here
 */
final class PendingFiles<T> {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private static final long MAX_RETRY_NANOS = TimeUnit.MINUTES.toNanos(5);

    /** So many times the delay doubles at most, which keeps the shift in range. */
    private static final int MAX_DOUBLINGS = 10;

    /** Reads a file from the disk. */
    @FunctionalInterface
    interface Source<T> {
        /** Returns null if there is no such file. */
        @Nullable T read() throws Exception;
    }

    /** Writes a file, or throws if the content isn't in it afterwards. */
    @FunctionalInterface
    interface Writer<T> {
        void write(Path file, T content) throws IOException;
    }

    /**
     * What a file has, or will have once it is written.
     *
     * @param content null if there is no file, or if it could not be read
     * @param failure why it could not be read, or null
     */
    record Known<T>(@Nullable T content, @Nullable Throwable failure) {
        /** Empty if there is no file. */
        Optional<T> get() throws IOException {
            if (this.failure != null) {
                throw new IOException("The file could not be read", this.failure);
            }
            return Optional.ofNullable(this.content);
        }
    }

    /**
     * @param done     completed once the newest content is in the file, or with why it could not be written
     * @param failures how many writes have failed in a row
     */
    private record PendingWrite(CompletableFuture<Void> done, int failures) {
    }

    /**
     * The state of one file. No record: the map tells two of them apart by identity.
     *
     * <p>A read and a write never overlap: nobody reads a file whose content is known, and a write waits for a read.
     */
    private static final class Entry<T> {
        /** Logins that need the content to stay. */
        private final int holds;

        /** Null if only the disk has it. */
        private final @Nullable Known<T> newest;

        /** Null if the newest content is in the file. */
        private final @Nullable PendingWrite pending;

        /** Whether a write is queued or running. If not, one that is pending has failed or waits for the read. */
        private final boolean writing;

        /** Done with what the file has, or with what was saved meanwhile. Null if nobody reads it. */
        private final @Nullable CompletableFuture<Known<T>> reading;

        private Entry(int holds, @Nullable Known<T> newest, @Nullable PendingWrite pending, boolean writing,
                @Nullable CompletableFuture<Known<T>> reading) {
            this.holds = holds;
            this.newest = newest;
            this.pending = pending;
            this.writing = writing;
            this.reading = reading;
        }

        private boolean isNeeded() {
            return this.holds > 0 || this.pending != null || this.reading != null;
        }
    }

    private final Writer<T> writer;
    private final DiskLane writes;
    private final long firstRetryNanos;
    private final ConcurrentHashMap<Path, Entry<T>> entries = new ConcurrentHashMap<>();
    private volatile boolean retriesEnded;

    /**
     * @param writes          runs the writes, and must not run them in the thread that asks
     * @param firstRetryNanos after the first failure. It doubles with each further one
     */
    PendingFiles(Writer<T> writer, DiskLane writes, long firstRetryNanos) {
        this.writer = writer;
        this.writes = writes;
        this.firstRetryNanos = firstRetryNanos;
    }

    /** Whoever reads the file from now on gets this content. Never waits. */
    void save(Path file, T content) {
        Known<T> newest = new Known<>(content, null);
        while (true) {
            Entry<T> current = this.entries.get(file);
            int holds = current == null ? 0 : current.holds;
            CompletableFuture<Known<T>> reading = current == null ? null : current.reading;
            PendingWrite pending = current == null || current.pending == null
                    ? new PendingWrite(new CompletableFuture<>(), 0) : current.pending;

            boolean isWriting = current != null && current.writing;
            boolean canWrite = reading == null;
            if (this.replace(file, current, new Entry<>(holds, newest, pending, isWriting || canWrite, reading))) {
                if (canWrite && !isWriting) {
                    this.writes.execute(() -> this.writeNewest(file));
                }
                return;
            }
        }
    }

    /**
     * The file's newest content. If it isn't in memory, this thread reads it, or waits for another one that already
     * does. It never waits for a write.
     */
    Known<T> load(Path file, Source<T> source) {
        CompletableFuture<Known<T>> reading = new CompletableFuture<>();
        while (true) {
            Entry<T> current = this.entries.get(file);
            if (current != null && current.newest != null) {
                return current.newest;
            }
            if (current != null && current.reading != null) {
                return current.reading.join();
            }
            int holds = current == null ? 0 : current.holds;
            if (this.replace(file, current, new Entry<>(holds, null, null, false, reading))) {
                break;
            }
        }

        Known<T> read;
        try {
            read = new Known<>(source.read(), null);
        } catch (Throwable t) {
            // For whoever asks. Others may wait for this read, so it has to end in any case.
            read = new Known<>(null, t);
        }
        Known<T> newest = this.endRead(file, read);
        reading.complete(newest);
        return newest;
    }

    /** Returns what was saved during the read, or else what was read. */
    private Known<T> endRead(Path file, Known<T> read) {
        while (true) {
            Entry<T> current = this.entry(file);
            Known<T> newest = current.newest == null ? read : current.newest;
            boolean isSaved = current.pending != null;
            if (this.replace(file, current, new Entry<>(current.holds, newest, current.pending, isSaved, null))) {
                if (isSaved) {
                    this.writes.execute(() -> this.writeNewest(file));
                }
                return newest;
            }
        }
    }

    /** The file's newest content, or null if it isn't in memory. Never touches the disk. */
    @Nullable Known<T> known(Path file) {
        Entry<T> current = this.entries.get(file);
        return current == null ? null : current.newest;
    }

    /** From now on, the content stays in memory once it is there. */
    void hold(Path file) {
        while (true) {
            Entry<T> current = this.entries.get(file);
            Entry<T> held = current == null ? new Entry<>(1, null, null, false, null)
                    : new Entry<>(current.holds + 1, current.newest, current.pending, current.writing,
                            current.reading);
            if (this.replace(file, current, held)) {
                return;
            }
        }
    }

    /** Ends one {@link #hold}. */
    void release(Path file) {
        while (true) {
            Entry<T> current = this.entry(file);
            if (this.replace(file, current, new Entry<>(current.holds - 1, current.newest, current.pending,
                    current.writing, current.reading))) {
                return;
            }
        }
    }

    /** Also tries those again that have failed. Adds a future for each, which fails if the file's write does. */
    void writeAll(List<CompletableFuture<Void>> results) {
        for (Map.Entry<Path, Entry<T>> file : this.entries.entrySet()) {
            PendingWrite pending = file.getValue().pending;
            if (pending != null) {
                results.add(pending.done);
                this.tryAgain(file.getKey(), pending);
            }
        }
    }

    /** The files whose newest content isn't on the disk. */
    List<Path> unwritten() {
        List<Path> files = new ArrayList<>();
        for (Map.Entry<Path, Entry<T>> file : this.entries.entrySet()) {
            if (file.getValue().pending != null) {
                files.add(file.getKey());
            }
        }
        return files;
    }

    /** Only {@link #writeAll} tries again what has failed from now on. */
    void endRetries() {
        this.retriesEnded = true;
    }

    /** For tests. */
    boolean isEmpty() {
        return this.entries.isEmpty();
    }

    private void writeNewest(Path file) {
        // Nobody else writes it, and until it is written nobody forgets it.
        Known<T> written = Objects.requireNonNull(this.entry(file).newest);
        Throwable failure = null;
        try {
            this.writer.write(file, Objects.requireNonNull(written.content));
        } catch (Throwable t) {
            failure = t;
        }

        while (true) {
            Entry<T> current = this.entry(file);
            PendingWrite ended = Objects.requireNonNull(current.pending);
            if (current.newest != written) {
                if (failure != null) {
                    LOGGER.warn("{} could not be written. There is newer content, which is tried next", file,
                            failure);
                }
                // Behind the files that wait already.
                this.writes.execute(() -> this.writeNewest(file));
                return;
            }

            PendingWrite next = failure == null ? null
                    : new PendingWrite(new CompletableFuture<>(), ended.failures + 1);
            if (this.replace(file, current, new Entry<>(current.holds, written, next, false, null))) {
                this.endWrite(file, ended, next, failure);
                return;
            }
        }
    }

    /**
     * @param next    null if the write succeeded
     * @param failure null if the write succeeded
     */
    private void endWrite(Path file, PendingWrite ended, @Nullable PendingWrite next, @Nullable Throwable failure) {
        if (next == null || failure == null) {
            if (ended.failures > 0) {
                LOGGER.info("{} has been written after {} failures", file, ended.failures);
            }
            ended.done.complete(null);
            return;
        }

        if (!this.retriesEnded) {
            long delay = Math.min(this.firstRetryNanos << Math.min(ended.failures, MAX_DOUBLINGS), MAX_RETRY_NANOS);
            this.writes.retryAfter(delay, () -> {
                if (!this.retriesEnded) {
                    this.tryAgain(file, next);
                }
            });
        }
        if (ended.failures == 0) {
            LOGGER.error("{} could not be written. Its content is kept in memory and tried again", file, failure);
        } else {
            LOGGER.error("{} could still not be written after {} attempts: {}", file, next.failures,
                    failure.toString());
        }
        ended.done.completeExceptionally(failure);
    }

    /** Does nothing if the write is queued or has ended by now. So each failure leads to one more try at most. */
    private void tryAgain(Path file, PendingWrite failed) {
        while (true) {
            Entry<T> current = this.entries.get(file);
            if (current == null || current.pending != failed || current.writing || current.reading != null) {
                return;
            }
            if (this.replace(file, current, new Entry<>(current.holds, current.newest, failed, true, null))) {
                this.writes.execute(() -> this.writeNewest(file));
                return;
            }
        }
    }

    /** For a file that something still needs. */
    private Entry<T> entry(Path file) {
        return Objects.requireNonNull(this.entries.get(file), () -> "nothing is known of " + file);
    }

    /** Returns false if the state isn't the current one any more. */
    private boolean replace(Path file, @Nullable Entry<T> current, Entry<T> next) {
        if (current == null) {
            return this.entries.putIfAbsent(file, next) == null;
        }
        return next.isNeeded() ? this.entries.replace(file, current, next) : this.entries.remove(file, current);
    }
}
