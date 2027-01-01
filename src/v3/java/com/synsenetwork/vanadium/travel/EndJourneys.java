package com.synsenetwork.vanadium.travel;

import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Who waits in the End portals or End gateways of one level, and for which chunks. A traveller that doesn't ask any
 * more is forgotten with everything that was done for it. After a failure it waits for a while and tries again.
 * {@link HeldJourneys} owns it. Knows the travellers only as keys, so that tests need no level. Server thread.
 *
 * @param <T> the traveller, by identity
 */
public final class EndJourneys<T> implements AutoCloseable {
    /** So many ticks a traveller may not ask and go on with the same journey. Chosen, not measured. */
    static final int PATIENCE_TICKS = 5;

    /** Between a failure and the next try. As long as most entities can't use a portal again in vanilla. */
    static final int RETRY_TICKS = 300;

    /** Hears of each failure while the journey still holds what has failed. */
    @FunctionalInterface
    public interface FailureListener<T> {
        /** @param cause what {@code arrival} threw, or null if it only said that it has failed */
        void failed(T traveller, ChunkLoad arrival, @Nullable RuntimeException cause);
    }

    static final class Journey {
        /** Where the traveller stands still meanwhile, or null if it doesn't. */
        @Nullable Vec3 heldAt;

        /** What has to be there before the traveller can go, or null between a failure and the next try. */
        private @Nullable ChunkLoad arrival;

        /** The {@link EndJourneys}' ticks in which the traveller last asked, and in which the last try failed. */
        private int lastTick;
        private int failedTick;

        private Journey(ChunkLoad arrival) {
            this.arrival = arrival;
        }

        @Nullable ChunkLoad arrival() {
            return this.arrival;
        }
    }

    private final Function<T, ChunkLoad> arrivals;
    private final FailureListener<T> onFailure;
    private final Predicate<T> isPresent;
    private final Predicate<T> isFrozen;

    private final Reference2ObjectOpenHashMap<T, Journey> journeys = new Reference2ObjectOpenHashMap<>();

    /** They stay until the end of the tick, when what comes after them has asked for its own chunks. */
    private final List<ChunkLoad> ended = new ArrayList<>();
    private int tick;

    private long departed;
    private long dropped;
    private long failed;

    /**
     * @param arrivals  what a traveller needs on the other side. Asks for nothing yet
     * @param isPresent whether a traveller is alive and in the level
     * @param isFrozen  whether a traveller can't ask, because it doesn't tick
     */
    EndJourneys(Function<T, ChunkLoad> arrivals, FailureListener<T> onFailure, Predicate<T> isPresent,
                Predicate<T> isFrozen) {
        this.arrivals = arrivals;
        this.onFailure = onFailure;
        this.isPresent = isPresent;
        this.isFrozen = isFrozen;
    }

    EndProgress progress() {
        return new EndProgress(this.journeys.size(), this.departed, this.dropped, this.failed);
    }

    /** The journey of a traveller who is in the portal in this tick, which begins if there is none. */
    Journey resume(T traveller) {
        Journey journey = this.journeys.get(traveller);
        if (journey == null) {
            journey = new Journey(this.arrivals.apply(traveller));
            this.journeys.put(traveller, journey);
        }
        journey.lastTick = this.tick;
        return journey;
    }

    /** Null if the traveller has none. */
    @Nullable Journey get(T traveller) {
        return this.journeys.get(traveller);
    }

    /** Whether the traveller can go, if it does so before anything else happens. Never waits. */
    boolean isReady(T traveller, Journey journey) {
        if (journey.arrival == null) {
            if (this.tick - journey.failedTick < RETRY_TICKS) {
                return false;
            }
            journey.arrival = this.arrivals.apply(traveller);
        }

        ChunkLoad arrival = journey.arrival;
        Future.State state;
        RuntimeException cause = null;
        try {
            state = arrival.state();
        } catch (RuntimeException e) {
            // One traveller's search must not end the server. The listener reports it.
            state = Future.State.FAILED;
            cause = e;
        }
        if (state == Future.State.FAILED || state == Future.State.CANCELLED) {
            this.fail(traveller, journey, arrival, cause);
        }
        return state == Future.State.SUCCESS;
    }

    private void fail(T traveller, Journey journey, ChunkLoad arrival, @Nullable RuntimeException cause) {
        this.failed++;
        journey.failedTick = this.tick;
        journey.arrival = null;
        try {
            this.onFailure.failed(traveller, arrival, cause);
        } finally {
            arrival.close();
        }
    }

    /** When the traveller goes, which it does once. */
    void depart(T traveller) {
        if (this.end(traveller)) {
            this.departed++;
        }
    }

    /** When the traveller can't or doesn't want to go any more. Does nothing for who has no journey. */
    void drop(T traveller) {
        if (this.end(traveller)) {
            this.dropped++;
        }
    }

    private boolean end(T traveller) {
        Journey journey = this.journeys.remove(traveller);
        if (journey == null) {
            return false;
        }
        if (journey.arrival != null) {
            this.ended.add(journey.arrival);
        }
        return true;
    }

    /** After all travellers have asked: forgets those that didn't. */
    void endTick() {
        ObjectIterator<Reference2ObjectMap.Entry<T, Journey>> waiting =
                this.journeys.reference2ObjectEntrySet().fastIterator();
        while (waiting.hasNext()) {
            Reference2ObjectMap.Entry<T, Journey> entry = waiting.next();
            T traveller = entry.getKey();
            Journey journey = entry.getValue();
            if (!this.isPresent.test(traveller)
                    || this.tick - journey.lastTick > PATIENCE_TICKS && !this.isFrozen.test(traveller)) {
                this.dropped++;
                if (journey.arrival != null) {
                    this.ended.add(journey.arrival);
                }
                waiting.remove();
            }
        }

        this.ended.forEach(ChunkLoad::close);
        this.ended.clear();
        this.tick++;
    }

    /** Lets go of all chunks and ends all searches. Calling it again does nothing. */
    @Override
    public void close() {
        for (Journey journey : this.journeys.values()) {
            if (journey.arrival != null) {
                journey.arrival.close();
            }
        }
        this.journeys.clear();
        this.ended.forEach(ChunkLoad::close);
        this.ended.clear();
    }
}
