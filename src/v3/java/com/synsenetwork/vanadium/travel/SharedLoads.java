package com.synsenetwork.vanadium.travel;

import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Loads the same chunks once for all who wait for them, and lets go of them after the last one. A farm can send
 * hundreds of items at a time through one End portal. Who waits for other chunks has a load apart. Server thread.
 *
 * @param <D> what decides which chunks are needed. Two that are equal need the same
 */
public final class SharedLoads<D> {
    private static final class Loaded<D> {
        private final D destination;
        private final ChunkLoad load;
        private int users;

        private Loaded(D destination, ChunkLoad load) {
            this.destination = destination;
            this.load = load;
        }
    }

    /** One user's. Goes on to other chunks when the destination changes. */
    private final class Share implements ChunkLoad {
        private final Supplier<D> destination;
        private @Nullable Loaded<D> loaded;

        private Share(Supplier<D> destination) {
            this.destination = destination;
        }

        @Override
        public Future.State state() {
            D current = this.destination.get();
            if (this.loaded == null || !this.loaded.destination.equals(current)) {
                Loaded<D> old = this.loaded;
                this.loaded = SharedLoads.this.take(current);
                if (old != null) {
                    SharedLoads.this.release(old);
                }
            }
            return this.loaded.load.state();
        }

        @Override
        public void close() {
            if (this.loaded != null) {
                SharedLoads.this.release(this.loaded);
                this.loaded = null;
            }
        }
    }

    private final Function<D, ChunkLoad> open;

    /** Those that new users get. A failed one is replaced here, and the users it has still keep it. */
    private final Map<D, Loaded<D>> current = new HashMap<>();

    /** @param open begins to load the chunks of a destination */
    public SharedLoads(Function<D, ChunkLoad> open) {
        this.open = open;
    }

    /** Asks for nothing before its first {@link ChunkLoad#state}. */
    public ChunkLoad share(Supplier<D> destination) {
        return new Share(destination);
    }

    private Loaded<D> take(D destination) {
        Loaded<D> taken = this.current.get(destination);
        if (taken == null || hasFailed(taken.load)) {
            taken = new Loaded<>(destination, this.open.apply(destination));
            this.current.put(destination, taken);
        }
        taken.users++;
        return taken;
    }

    /** A failure is final, and who tries again needs another load than those who haven't heard of it yet. */
    private static boolean hasFailed(ChunkLoad load) {
        Future.State state = load.state();
        return state == Future.State.FAILED || state == Future.State.CANCELLED;
    }

    private void release(Loaded<D> loaded) {
        loaded.users--;
        if (loaded.users == 0) {
            this.current.remove(loaded.destination, loaded);
            loaded.load.close();
        }
    }
}
