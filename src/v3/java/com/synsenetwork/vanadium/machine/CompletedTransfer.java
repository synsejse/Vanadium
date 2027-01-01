package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.inventory.ContainerInventory;
import org.jspecify.annotations.Nullable;

/**
 * What one turn of a hopper has moved: a push, a pull or both. The containers it didn't touch are null.
 *
 * @param destination what the hopper pushed into
 * @param source      what it pulled from
 */
record CompletedTransfer(Change hopper, @Nullable Change destination, @Nullable Change source) {
    /**
     * What the turn made of one container. All changes in one life follow each other by revision, whichever hoppers
     * made them, so the server thread can repeat them in that order.
     *
     * @param life     of the image that the turn started from
     * @param revision of the same image; the turn published the next one
     * @param after    what the container has then
     */
    record Change(long life, long revision, ContainerInventory after) {
    }

    /** @param index as in {@link MirroredHopper#containers} */
    @Nullable Change change(int index) {
        return switch (index) {
            case 0 -> this.hopper;
            case 1 -> this.destination;
            case 2 -> this.source;
            default -> throw new IllegalArgumentException("a hopper has no container " + index);
        };
    }
}
