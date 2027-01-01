package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.publication.Kind;

/**
 * What a hopper's turn has moved and the server thread hasn't installed yet, published together with the containers'
 * new images. Each life is that of the image that the turn started from, or {@link #UNTOUCHED}.
 *
 * @param destination what the hopper pushed into
 * @param source      what it pulled from
 */
record CompletedTransfer(long hopper, long destination, long source) {
    static final Kind<CompletedTransfer> KIND = Kind.inMemory(302, "completed transfer");

    /** No image that holds something has this life. */
    static final long UNTOUCHED = 0;

    /** @param index as in {@link MirroredHopper#containers} */
    long life(int index) {
        return switch (index) {
            case 0 -> this.hopper;
            case 1 -> this.destination;
            case 2 -> this.source;
            default -> throw new IllegalArgumentException("a hopper has no container " + index);
        };
    }
}
