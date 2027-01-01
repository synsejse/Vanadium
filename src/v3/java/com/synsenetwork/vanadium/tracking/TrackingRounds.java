package com.synsenetwork.vanadium.tracking;

import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

import java.util.NoSuchElementException;

/**
 * Vanilla's round over everything that a level tracks, in each tick, without the entities with turns that have nothing
 * to send. Vanilla still visits all others and sends what there is to send. Belongs to the level's {@code ChunkMap} and
 * lasts as long. Server thread.
 *
 * <p>Each entity is still asked in each round. Anybody may write the public fields that ask for an update, such as
 * {@code Entity.needsSync}, and nobody hears of that.
 */
public final class TrackingRounds {
    /** Of {@link RoundProgress}. */
    private long asked;
    private long passed;

    public static TrackingRounds of(ServerLevel level) {
        return ((TrackingRoundsAccess) level.getChunkSource().chunkMap).vanadium$rounds();
    }

    /**
     * Those that vanilla has to visit, for one loop. Each entity is asked when the loop gets to it, as what vanilla
     * does for an earlier one can change it.
     *
     * @param trackers all of the level's, which are {@link RoundAccess}
     */
    public <T> ObjectCollection<T> changed(ObjectCollection<T> trackers) {
        return new AbstractObjectCollection<>() {
            @Override
            public ObjectIterator<T> iterator() {
                return new Round<>(trackers.iterator());
            }

            @Override
            public int size() {
                throw new UnsupportedOperationException("Only the round itself finds out how many have changed");
            }
        };
    }

    public RoundProgress progress() {
        return new RoundProgress(this.asked, this.passed);
    }

    private final class Round<T> implements ObjectIterator<T> {
        private final ObjectIterator<T> trackers;

        /** The one that was found last and not handed out, or null. */
        private @Nullable T next;

        private Round(ObjectIterator<T> trackers) {
            this.trackers = trackers;
        }

        @Override
        public boolean hasNext() {
            while (this.next == null && this.trackers.hasNext()) {
                T tracker = this.trackers.next();
                TrackingRounds.this.asked++;
                if (((RoundAccess) tracker).vanadium$passUnchanged()) {
                    TrackingRounds.this.passed++;
                } else {
                    this.next = tracker;
                }
            }
            return this.next != null;
        }

        @Override
        public T next() {
            if (!this.hasNext()) {
                throw new NoSuchElementException();
            }
            T tracker = this.next;
            this.next = null;
            return tracker;
        }
    }
}
