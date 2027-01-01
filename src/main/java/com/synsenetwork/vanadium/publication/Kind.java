package com.synsenetwork.vanadium.publication;

/**
 * What a slot is about, such as vehicle roots or block pages, and the type of its values. Each kind is one constant:
 * two kinds are never equal, and no two that are used together share an order.
 *
 * @param <T> the values, which nobody changes once they are in a {@link Plan}
 */
public final class Kind<T> {
    /** Its place in the order in which plans claim slots, after the dimension. */
    private final int order;
    private final String name;
    private final boolean saved;

    private Kind(int order, String name, boolean saved) {
        this.order = order;
        this.name = name;
        this.saved = saved;
    }

    /** A kind whose changes belong in the world's files: every {@link SaveCuts.Cut} has them. */
    public static <T> Kind<T> saved(int order, String name) {
        return new Kind<>(order, name, true);
    }

    /** A kind that lives only as long as the server, such as a session or an index that loading builds again. */
    public static <T> Kind<T> inMemory(int order, String name) {
        return new Kind<>(order, name, false);
    }

    int order() {
        return this.order;
    }

    boolean isSaved() {
        return this.saved;
    }

    @Override
    public String toString() {
        return this.name;
    }
}
