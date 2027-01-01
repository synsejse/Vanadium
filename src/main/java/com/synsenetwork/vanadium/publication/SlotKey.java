package com.synsenetwork.vanadium.publication;

/**
 * Which slot: the full identity of an owner, and its place in the one order in which all plans claim.
 *
 * @param dimension the server's number for the dimension, or one of its own for what belongs to none
 * @param high      the upper half of a UUID, or 0 where {@code low} says it all
 * @param low       the lower half of a UUID, a packed position or another number that is unique within the kind
 */
public record SlotKey<T>(int dimension, Kind<T> kind, long high, long low) implements Comparable<SlotKey<?>> {
    public SlotKey(int dimension, Kind<T> kind, long low) {
        this(dimension, kind, 0, low);
    }

    @Override
    public int compareTo(SlotKey<?> other) {
        if (this.dimension != other.dimension) {
            return Integer.compare(this.dimension, other.dimension);
        }
        if (this.kind != other.kind) {
            if (this.kind.order() == other.kind.order()) {
                throw new IllegalStateException(this.kind + " and " + other.kind + " share an order");
            }
            return Integer.compare(this.kind.order(), other.kind.order());
        }
        if (this.high != other.high) {
            return Long.compare(this.high, other.high);
        }
        return Long.compare(this.low, other.low);
    }
}
