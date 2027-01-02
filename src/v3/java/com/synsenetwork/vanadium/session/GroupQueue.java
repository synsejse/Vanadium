package com.synsenetwork.vanadium.session;

import it.unimi.dsi.fastutil.HashCommon;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The groups that wait in a {@link PacketOutput}, in the order in which threads claimed their places. Any thread adds
 * in two steps, {@link #claim} and {@link #publish}, and never waits. One turn at a time takes.
 *
 * <p>A claimed place that is still empty hides what follows it: the queue has nothing to take until the thread that
 * claimed it publishes. Nobody spins for that thread, so it has to wake the output afterwards.
 *
 * <p>The places are reused. The queue doesn't count them: {@link PacketOutput} admits a group before it claims, and
 * gives its space back only after the group is taken. Accesses are volatile unless noted, as a thread that publishes
 * and a turn that ends each write first and then look for what the other one wrote.
 */
final class GroupQueue {
    /** Places that are allocated together when the first of them is used. */
    private static final int SEGMENT_PLACES = 1024;

    private final int capacity;
    private final int segmentPlaces;
    private final AtomicReferenceArray<@Nullable AtomicReferenceArray<@Nullable PacketGroup>> segments;

    /** The next place to claim. Places count up for the life of the queue. */
    private final AtomicLong tail = new AtomicLong();

    /** The next place to take from. Only turns write it. */
    private volatile long head;

    /** @param maxGroups how many places are claimed and not taken at most, which the caller ensures */
    GroupQueue(int maxGroups) {
        this.capacity = HashCommon.nextPowerOfTwo(maxGroups);
        this.segmentPlaces = Math.min(this.capacity, SEGMENT_PLACES);
        this.segments = new AtomicReferenceArray<>(this.capacity / this.segmentPlaces);
    }

    /** Takes the next place, which the caller must {@link #publish}. Any thread. */
    long claim() {
        return this.tail.getAndIncrement();
    }

    /** Fills a place of {@link #claim}. Any thread. */
    void publish(long place, PacketGroup group) {
        int segment = this.segmentOf(place);
        AtomicReferenceArray<@Nullable PacketGroup> places = this.segments.get(segment);
        if (places == null) {
            AtomicReferenceArray<@Nullable PacketGroup> created = new AtomicReferenceArray<>(this.segmentPlaces);
            places = this.segments.compareAndExchange(segment, null, created);
            if (places == null) {
                places = created;
            }
        }
        places.set(this.indexOf(place), group);
    }

    /** Whether everything before {@code place} is taken, and it isn't. Any thread. */
    boolean isNext(long place) {
        return this.head == place;
    }

    /** Whether there is a group to take. Any thread; a turn that takes meanwhile can make the answer wrong. */
    boolean hasNext() {
        long place = this.head;
        AtomicReferenceArray<@Nullable PacketGroup> places = this.segments.get(this.segmentOf(place));
        return places != null && places.get(this.indexOf(place)) != null;
    }

    /** Whether no place is claimed, so that nothing is hidden either. Only for turns. */
    boolean isEmpty() {
        return this.head == this.tail.get();
    }

    /** The next group, or null if its place is not claimed or still empty. Only for turns. */
    @Nullable PacketGroup poll() {
        long place = this.head;
        AtomicReferenceArray<@Nullable PacketGroup> places = this.segments.get(this.segmentOf(place));
        if (places == null) {
            return null;
        }

        int index = this.indexOf(place);
        PacketGroup group = places.get(index);
        if (group != null) {
            // Visible with the head at the latest, and nobody fills the place again before that.
            places.setRelease(index, null);
            this.head = place + 1;
        }
        return group;
    }

    private int segmentOf(long place) {
        return (int) (place & this.capacity - 1) / this.segmentPlaces;
    }

    private int indexOf(long place) {
        return (int) place & this.segmentPlaces - 1;
    }
}
