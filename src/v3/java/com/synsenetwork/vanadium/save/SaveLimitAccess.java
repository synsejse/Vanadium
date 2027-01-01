package com.synsenetwork.vanadium.save;

import java.util.function.Consumer;

/** What keeps changes of a level in memory that could not be saved. */
public interface SaveLimitAccess {
    /**
     * @param stop is told why, as in "the server stops, because", when too much is kept. That can be more than once and
     *             on any thread. It must not wait
     */
    void vanadium$onTooManyKept(Consumer<String> stop);
}
