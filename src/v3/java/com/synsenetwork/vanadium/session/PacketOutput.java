package com.synsenetwork.vanadium.session;

import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What one connection sends, in order. Any thread appends whole groups without waiting, and a group that does not fit
 * is refused. At most one turn of an output is queued or running: it writes while the client keeps up, up to its share
 * ({@link OutputLimits}), and then lets the other connections of the event loop go first.
 *
 * <p>A turn costs a wake of the event loop and a system call, however little it writes. What comes in many small groups
 * from many threads can therefore wait a moment for the others ({@link #tryAppendSoon}).
 *
 * <p>A client that stops reading fills its own queue, and is disconnected when it has read nothing for too long.
 */
public final class PacketOutput implements Runnable, AutoCloseable {
    private static final int BYTE_BITS = 40;
    private static final long CLOSED = Long.MIN_VALUE;

    static final long MAX_BYTES = (1L << BYTE_BITS) - 1;
    static final int MAX_PACKETS = (1 << 63 - BYTE_BITS) - 1;

    /** A nonblocking wake on any thread, including a simulation worker that finds the event loop shut down. */
    @FunctionalInterface
    public interface SpaceListener {
        void wake();
    }

    /** What became of a group. */
    public enum Admission {
        /** It will be written, unless the output is closed or the connection closes or fails first. */
        ACCEPTED,
        /** Nothing of it is in the stream. {@link #onSpace} tells when to try again. */
        FULL,
        CLOSED
    }

    /** The end of the stream, and what follows once it is written. */
    private record Last(PacketGroup group, Runnable afterwards) {
    }

    private final PacketTransport transport;
    private final OutputLimits limits;

    /**
     * Has a place for each packet that {@link OutputLimits} admits, and so for each group, as none is empty. Visible
     * only for tests, which hold a thread between the place it claimed and the group it puts there.
     */
    final GroupQueue queue;

    /**
     * Retained bytes of the groups that are accepted and not written, their packets above {@link #BYTE_BITS}, and
     * {@link #CLOSED}. A group counts from before it is in the queue.
     */
    private final AtomicLong admitted = new AtomicLong();

    /** Not in the queue, as groups accepted before it can still be on their way there. Null before the end. */
    private volatile @Nullable Last last;

    /** A turn is queued or running. Whoever sets it is the only one to take from the queue. */
    private final AtomicBoolean scheduled = new AtomicBoolean();

    /**
     * The next turn must not wait for {@link #gathering}. Cleared by each turn before it looks at the queue, and set
     * again for what it leaves there, also if that is hidden behind a group that another thread is still adding.
     */
    private volatile boolean urgent;

    /** A timer is set that gives a turn to what {@link #tryAppendSoon} has put in the queue. */
    private final AtomicBoolean gathering = new AtomicBoolean();

    /** When the last turn began. Only turns write it. */
    private volatile long lastTurnNanos;

    private final Queue<SpaceListener> spaceListeners = new ConcurrentLinkedQueue<>();

    /** A group was refused since the listeners last heard of space. */
    private volatile boolean refused;

    /** Nothing more is written. */
    private volatile boolean ended;

    /** The listeners heard of the end. */
    private volatile boolean endNoted;

    private volatile boolean stallTimerFired;

    /** A turn found work that the client has no room for, and a timer is set. Only turns write it. */
    private volatile boolean stalled;

    /** Only turns use these. */
    private boolean stallTimerArmed;
    private long stalledSinceNanos;

    private PacketOutput(PacketTransport transport, OutputLimits limits) {
        this.transport = transport;
        this.limits = limits;
        this.queue = new GroupQueue(limits.queuedPackets());
        this.lastTurnNanos = transport.nanoTime() - limits.gatherNanos();
    }

    public static PacketOutput open(PacketTransport transport, OutputLimits limits) {
        PacketOutput output = new PacketOutput(transport, limits);
        transport.listen(output::wake);
        return output;
    }

    /** Order a receipt or a change of level after the play packets already sent on this connection. Any thread. */
    public void afterPackets(Runnable task) {
        try {
            this.transport.execute(task);
        } catch (RejectedExecutionException _) {
            // The connection is closing and the client cannot receive any more receipts.
        }
    }

    /**
     * Has {@code listener} run after a refused group when there is space again, and when the output closes. It runs in
     * a turn of this output, or on the thread whose turn the connection refuses, so it only appends or wakes
     * somebody. Listeners stay for the life of the output. Any thread.
     */
    public void onSpace(SpaceListener listener) {
        this.spaceListeners.add(listener);
    }

    /** Appends all of {@code group} or nothing. Any thread; those of one thread stay in order. */
    public Admission tryAppend(PacketGroup group) {
        Admission admission = this.reservePlace(group);
        if (admission == Admission.ACCEPTED) {
            this.enqueue(group);
        }
        return admission;
    }

    /**
     * {@link #tryAppend} for a group that may share its turn with others. It has the same place in the stream. If the
     * last turn was less than {@link OutputLimits#gatherNanos} ago, the next one waits for the rest of that time,
     * unless something else needs it earlier.
     */
    public Admission tryAppendSoon(PacketGroup group) {
        Admission admission = this.reservePlace(group);
        if (admission == Admission.ACCEPTED) {
            this.publishSoon(this.queue.claim(), group);
        }
        return admission;
    }

    private Admission reservePlace(PacketGroup group) {
        this.checkAppendable(group);
        if (group.isEmpty()) {
            throw new IllegalArgumentException("An empty group has no place in the stream");
        }
        return this.reserve(group, 0);
    }

    /**
     * Ends the stream with {@code last}, which may be empty or end the protocol, and runs {@code afterwards} once, in
     * the turn that wrote it. Every accepted group is written before it, also one that another thread is still
     * appending. Neither happens if the output is closed or the connection closes or fails first. The client may not
     * have read the end by then: a disconnect is an empty end, after which vanilla sends the reason and closes the
     * connection. Any thread.
     */
    public Admission tryFinish(PacketGroup last, Runnable afterwards) {
        this.checkFits(last);
        for (int i = 0; i < last.packets().size() - 1; i++) {
            if (last.packets().get(i).isTerminal()) {
                throw new IllegalArgumentException("Packets follow " + last.packets().get(i).type()
                        + ", which ends the protocol");
            }
        }

        Admission admission = this.reserve(last, CLOSED);
        if (admission == Admission.ACCEPTED) {
            this.last = new Last(last, afterwards);
            this.wakeNow();
        }
        return admission;
    }

    /** @throws IllegalArgumentException if {@code group} ends the protocol or is larger than the whole queue */
    void checkAppendable(PacketGroup group) {
        this.checkFits(group);
        for (Packet<?> packet : group.packets()) {
            if (packet.isTerminal()) {
                throw new IllegalArgumentException(packet.type() + " ends the protocol: use tryFinish");
            }
        }
    }

    private void checkFits(PacketGroup group) {
        if (group.packets().size() > this.limits.queuedPackets()
                || group.retainedBytes() > this.limits.queuedBytes()) {
            throw new IllegalArgumentException("A group of " + group.packets().size() + " packets and "
                    + group.retainedBytes() + " bytes never fits into " + this.limits);
        }
    }

    /** Packets accepted but not written, for reports. Any thread. */
    public int queuedPackets() {
        return (int) ((this.admitted.get() & ~CLOSED) >>> BYTE_BITS);
    }

    /** Retained bytes of queued packets, for reports. Any thread. */
    public long queuedBytes() {
        return this.admitted.get() & MAX_BYTES;
    }

    /** Whether packets wait for a client to read, for reports. Any thread. */
    public boolean isStalled() {
        return this.stalled;
    }

    /** Whether the stream takes no more groups. */
    public boolean isClosed() {
        return this.admitted.get() < 0;
    }

    /** Drops what is not written yet. The connection stays open. Any thread, any number of times. */
    @Override
    public void close() {
        this.admitted.getAndUpdate(before -> before | CLOSED);
        this.ended = true;
        this.wake();
    }

    /**
     * Takes the space of a group. Once it is accepted, the end of the stream waits for its {@link #enqueue}. Both are
     * visible only for tests, which hold an appending thread between the two.
     *
     * @param closing {@link #CLOSED} for the last group, otherwise 0
     */
    Admission reserve(PacketGroup group, long closing) {
        Admission admission = this.admit(group, closing);
        if (admission == Admission.FULL) {
            // Noted before the second look: a turn that frees space after it sees the note.
            this.refused = true;
            admission = this.admit(group, closing);
        }
        return admission;
    }

    /** Puts a group in the queue that {@link #reserve} accepted. */
    void enqueue(PacketGroup group) {
        this.queue.publish(this.queue.claim(), group);
        this.wakeNow();
    }

    /** Fills a place of the queue with a group that can wait. Visible only for tests, like {@link #queue}. */
    void publishSoon(long place, PacketGroup group) {
        this.queue.publish(place, group);
        // What follows the group may have had its turn already, which did not get past this place.
        if (this.queue.isNext(place) && this.urgent) {
            this.wakeNow();
        } else {
            this.wakeSoon();
        }
    }

    private Admission admit(PacketGroup group, long closing) {
        while (true) {
            long before = this.admitted.get();
            if (before < 0) {
                return Admission.CLOSED;
            }

            long after = before + charge(group);
            if ((before >>> BYTE_BITS) + group.packets().size() > this.limits.queuedPackets()
                    || (before & MAX_BYTES) + group.retainedBytes() > this.limits.queuedBytes()) {
                return Admission.FULL;
            }
            if (this.admitted.compareAndSet(before, after | closing)) {
                return Admission.ACCEPTED;
            }
        }
    }

    private static long charge(PacketGroup group) {
        return ((long) group.packets().size() << BYTE_BITS) + group.retainedBytes();
    }

    /** For new work. A turn that is running takes another one for it if it has missed it. */
    private void wakeNow() {
        this.urgent = true;
        this.wake();
    }

    /** For a group that is in the queue already. */
    private void wakeSoon() {
        // The timer clears this before it looks at the queue, so it finds the group.
        if (this.gathering.get()) {
            return;
        }

        long waitNanos = this.lastTurnNanos + this.limits.gatherNanos() - this.transport.nanoTime();
        if (waitNanos <= 0) {
            this.wakeNow();
            return;
        }
        if (!this.gathering.compareAndSet(false, true)) {
            return;
        }

        try {
            this.transport.schedule(this::endGathering, waitNanos);
        } catch (RejectedExecutionException _) {
            // The event loop is shut down, which a wake deals with.
            this.endGathering();
        }
    }

    private void endGathering() {
        this.gathering.set(false);
        // Another turn may have taken everything meanwhile, or the next group is still missing and brings its own wake.
        if (this.queue.hasNext()) {
            this.wakeNow();
        }
    }

    private void wake() {
        if (!this.scheduled.compareAndSet(false, true)) {
            return;
        }

        try {
            this.transport.execute(this);
        } catch (RejectedExecutionException _) {
            // The event loop is shut down or the connection ends. This thread has the turn, and nobody is left to
            // write for.
            this.discard();
            this.scheduled.set(false);
            // A group can have come after the queue was cleared, from a thread that left it to this one.
            if (this.needsTurn()) {
                this.wake();
            }
        }
    }

    /** One turn. */
    @Override
    public void run() {
        this.urgent = false;
        this.lastTurnNanos = this.transport.nanoTime();
        try {
            if (this.stallTimerFired) {
                this.stallTimerFired = false;
                this.stallTimerArmed = false;
            }

            if (!this.hasEnded()) {
                this.writeShare();
            }
            if (this.hasEnded()) {
                this.transport.detach();
                this.discard();
            }
        } finally {
            // Cleared before the check: whoever adds or wakes later schedules a turn of their own.
            this.scheduled.set(false);
            if (this.needsTurn()) {
                this.wake();
            }
        }
    }

    private boolean hasEnded() {
        return this.ended || !this.transport.isOpen();
    }

    private boolean needsTurn() {
        if (this.hasEnded()) {
            return !this.endNoted || this.queue.hasNext() || this.last != null;
        }
        // What came too late for the turn to note the stall needs another one. Then the timer or the client wakes it.
        // Work that is not urgent came with a timer of its own.
        return this.stallTimerFired
                || this.urgent && this.hasWork() && (this.transport.isWritable() || !this.stalled);
    }

    /** Whether there is something to write, if the client has room. */
    private boolean hasWork() {
        return this.queue.hasNext() || this.isLastNext();
    }

    /** False while an accepted group is not written. If it is not in the queue yet, its thread wakes the output. */
    private boolean isLastNext() {
        Last last = this.last;
        return last != null && this.admitted.get() == (charge(last.group) | CLOSED);
    }

    private void writeShare() {
        int packets = 0;
        long bytes = 0;
        while (this.hasWork() && !this.hasEnded() && this.transport.isWritable()
                && packets < this.limits.turnPackets() && bytes < this.limits.turnBytes()) {
            this.stalled = false;
            PacketGroup group = this.queue.poll();
            if (group == null) {
                this.writeLast();
                return;
            }

            this.write(group);
            packets += group.packets().size();
            bytes += group.retainedBytes();
        }

        // Nothing else wakes the output for what this turn leaves. If a place is still empty, no turn follows before
        // its thread has published, and then one follows at once.
        if (!this.queue.isEmpty() || this.isLastNext()) {
            this.urgent = true;
        }

        // A stall can be made of packets that vanilla wrote and did not flush.
        if (packets > 0 || this.hasWork()) {
            this.transport.flush();
        }
        if (packets > 0) {
            this.noteSpace();
        }

        // Also when the share is used up: no turn follows while the client has no room.
        if (this.hasWork() && !this.hasEnded() && !this.transport.isWritable()) {
            this.noteStall();
        }
    }

    private void writeLast() {
        Last last = Objects.requireNonNull(this.last);
        this.write(last.group);
        this.ended = true;
        this.transport.flush();
        // A failed write closes the connection, and then nobody got the end.
        if (this.transport.isOpen()) {
            last.afterwards.run();
        }
    }

    private void write(PacketGroup group) {
        boolean written = false;
        try {
            for (Packet<?> packet : group.packets()) {
                if (packet instanceof SharedMarker marker) {
                    SharedPacket<?> shared = marker.atWrite();
                    if (shared != null) {
                        this.transport.writeShared(shared);
                    }
                    continue;
                }

                Packet<?> current = packet instanceof Acknowledgement waiting ? waiting.atWrite() : packet;
                if (current != null) {
                    this.transport.write(current);
                }
            }
            written = true;
        } finally {
            this.admitted.addAndGet(-charge(group));
            if (!written) {
                // What follows would build on half a group.
                this.close();
            }
        }
    }

    /** Disconnects a client that has been unwritable for too long, or has a later turn look again. */
    private void noteStall() {
        long now = this.transport.nanoTime();
        if (!this.stalled) {
            this.stalled = true;
            this.stalledSinceNanos = now;
        }

        long stalledNanos = now - this.stalledSinceNanos;
        if (stalledNanos >= this.limits.stallNanos()) {
            this.ended = true;
            this.transport.disconnect(stalledNanos);
            return;
        }

        // One timer at most, however often the client stalls. It can be from an earlier stall and come too soon.
        if (!this.stallTimerArmed) {
            this.stallTimerArmed = true;
            this.transport.schedule(this::stallTimerFired, this.limits.stallNanos() - stalledNanos);
        }
    }

    private void stallTimerFired() {
        this.stallTimerFired = true;
        this.wake();
    }

    private void noteSpace() {
        if (this.refused) {
            this.refused = false;
            this.spaceListeners.forEach(SpaceListener::wake);
        }
    }

    private void discard() {
        this.ended = true;
        this.admitted.getAndUpdate(before -> before | CLOSED);
        // Of what is dropped nobody needs the space: no group gets in any more. What a thread is still adding gets a
        // turn of its own.
        while (this.queue.poll() != null) {
            // Dropped.
        }
        this.last = null;
        if (!this.endNoted) {
            this.endNoted = true;
            this.spaceListeners.forEach(SpaceListener::wake);
        }
    }
}
