package com.synsenetwork.vanadium.live;

import java.util.function.Supplier;

/** What the live fixtures assert with. The first check that fails ends the run with its message. */
public final class Checks {
    private Checks() {
    }

    public static void check(boolean passed, String message) {
        if (!passed) {
            throw new AssertionError(message);
        }
    }

    /** For checks that run many thousand times, or whose message only makes sense once they fail. */
    public static void check(boolean passed, Supplier<String> message) {
        if (!passed) {
            throw new AssertionError(message.get());
        }
    }
}
