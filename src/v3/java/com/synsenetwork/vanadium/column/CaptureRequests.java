package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jctools.maps.NonBlockingHashMapLong;
import org.jctools.maps.NonBlockingHashSet;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongPredicate;

/**
 * The sections that turns found missing, each once, and the owners that wait for them. Any thread asks and none waits;
 * the host {@linkplain #serve serves}.
 */
final class CaptureRequests {
    /** When an owner asks again for what the host couldn't give it, such as a section of a chunk that isn't loaded. */
    private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private enum Outcome {
        CAPTURED,
        UNAVAILABLE
    }

    private static final class Request {
        /** Packed section position. */
        private final long section;
        private final NonBlockingHashSet<TurnHandle> waiting = new NonBlockingHashSet<>();

        /** Null until the host has looked at it. */
        private volatile @Nullable Outcome outcome;

        private Request(long section) {
            this.section = section;
        }

        /** Registers before it looks at the outcome, and {@link #finish} the other way round, so one of them wakes. */
        private void await(TurnHandle owner) {
            this.waiting.add(owner);
            Outcome outcome = this.outcome;
            if (outcome != null) {
                wake(owner, outcome);
            }
        }

        private void finish(Outcome outcome) {
            this.outcome = outcome;
            for (TurnHandle owner : this.waiting) {
                wake(owner, outcome);
            }
        }

        private static void wake(TurnHandle owner, Outcome outcome) {
            if (outcome == Outcome.CAPTURED) {
                owner.signal();
            } else {
                owner.schedule(System.nanoTime() + RETRY_NANOS);
            }
        }
    }

    /** How many sections can be asked for at a time. */
    private final int capacity;

    /** Those in {@link #queue}, by packed section position. */
    private final NonBlockingHashMapLong<Request> pending = new NonBlockingHashMapLong<>();
    private final Queue<Request> queue = new ConcurrentLinkedQueue<>();

    /** At least as many as are queued, and never more than {@link #capacity} of them. */
    private final AtomicInteger count = new AtomicInteger();

    private volatile boolean closed;

    CaptureRequests(int capacity) {
        this.capacity = capacity;
    }

    /**
     * Asks for a section. Returns false if there is no room for it or the server stops.
     *
     * @param section packed section position
     * @param owner   has a turn once the section may be there, or some time later if it can't be captured now or there
     *                is no room. Null if nobody waits
     */
    boolean request(long section, @Nullable TurnHandle owner) {
        if (this.closed) {
            return false;
        }

        Request request = this.pending.get(section);
        if (request == null) {
            if (this.count.incrementAndGet() > this.capacity) {
                this.count.decrementAndGet();
                if (owner != null) {
                    owner.schedule(System.nanoTime() + RETRY_NANOS);
                }
                return false;
            }

            Request created = new Request(section);
            request = this.pending.putIfAbsent(section, created);
            if (request == null) {
                request = created;
                this.queue.add(created);
            } else {
                this.count.decrementAndGet();
            }
        }
        if (owner != null) {
            request.await(owner);
        }
        return true;
    }

    /**
     * Host. Serves what was asked for before the call, oldest first, until the deadline is over; one request at least,
     * so that it always gets on.
     *
     * @param capture  gets a packed section position, and returns whether the section is published now
     * @param deadline in {@link System#nanoTime}
     */
    void serve(LongPredicate capture, long deadline) {
        int queued = this.count.get();
        for (int i = 0; i < queued; i++) {
            Request request = this.queue.poll();
            if (request == null) {
                return;
            }

            // First of all: who finds the section missing from now on asks anew, and isn't forgotten.
            this.pending.remove(request.section);
            this.count.decrementAndGet();
            request.finish(capture.test(request.section) ? Outcome.CAPTURED : Outcome.UNAVAILABLE);
            if (System.nanoTime() - deadline >= 0) {
                return;
            }
        }
    }

    /** Drops what is queued, without waking anybody, and takes nothing more. */
    void close() {
        this.closed = true;
        this.queue.clear();
        this.pending.clear();
    }
}
