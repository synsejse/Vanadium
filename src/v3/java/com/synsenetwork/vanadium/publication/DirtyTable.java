package com.synsenetwork.vanadium.publication;

import it.unimi.dsi.fastutil.HashCommon;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The last image that one publisher committed for each key in one save generation, absent ones included. The publisher
 * records only while it announces that generation, and a save cut reads it once nobody does, so neither locks it. Only
 * {@link #reserve} can meet the cut, and an array that one of them may be reading is never written by the other.
 */
final class DirtyTable {
    private static final int INITIAL_CAPACITY = 64;

    /** In place of the images once a save cut has them. */
    private static final @Nullable Image<?>[] RELEASED = new Image<?>[0];

    private final long generation;

    /** Open addressing by key, at most half full; the length is a power of two. */
    private final AtomicReference<@Nullable Image<?>[]> images =
            new AtomicReference<>(new Image<?>[INITIAL_CAPACITY]);

    /** The publisher's own. */
    private int size;

    DirtyTable(long generation) {
        this.generation = generation;
    }

    long generation() {
        return this.generation;
    }

    /** Makes room for so many more keys. False if a save cut has taken the images: the generation is over. */
    boolean reserve(int more) {
        @Nullable Image<?>[] current = this.images.get();
        if (current == RELEASED) {
            return false;
        }
        int needed = (this.size + more) * 2;
        if (needed <= current.length) {
            return true;
        }

        @Nullable Image<?>[] larger = new Image<?>[HashCommon.nextPowerOfTwo(needed)];
        for (Image<?> image : current) {
            if (image != null) {
                larger[indexOf(larger, image.slot().key())] = image;
            }
        }
        // Fails if the images were released meanwhile, which the copy would otherwise keep alive.
        return this.images.compareAndSet(current, larger);
    }

    /** Needs room made by {@link #reserve}; then it neither allocates nor fails. */
    void record(Image<?> image) {
        @Nullable Image<?>[] current = this.images.get();
        int index = indexOf(current, image.slot().key());
        if (current[index] == null) {
            this.size++;
        }
        current[index] = image;
    }

    void forEach(Consumer<Image<?>> action) {
        for (Image<?> image : this.images.get()) {
            if (image != null) {
                action.accept(image);
            }
        }
    }

    /** Lets go of the images once a save cut has them. */
    void release() {
        this.images.set(RELEASED);
    }

    /** Where the key is, or the free place for it. */
    private static int indexOf(@Nullable Image<?>[] images, SlotKey<?> key) {
        int mask = images.length - 1;
        int index = HashCommon.mix(key.hashCode()) & mask;
        while (true) {
            Image<?> present = images[index];
            if (present == null || present.slot().key().equals(key)) {
                return index;
            }
            index = (index + 1) & mask;
        }
    }
}
