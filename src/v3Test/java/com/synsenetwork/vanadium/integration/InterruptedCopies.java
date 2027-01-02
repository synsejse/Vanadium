package com.synsenetwork.vanadium.integration;

import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Runs something in the middle of each copy of one container until it is closed, on the thread that copies. What that
 * throws fails the copy. Copies of other containers go on as usual.
 */
public final class InterruptedCopies implements AutoCloseable {
    /** Static, because the mixin asks it. Null while nothing is interrupted. */
    private static volatile @Nullable InterruptedCopies current;

    private final PalettedContainer<?> container;
    private final Runnable duringCopy;

    private InterruptedCopies(PalettedContainer<?> container, Runnable duringCopy) {
        this.container = container;
        this.duringCopy = duringCopy;
    }

    static InterruptedCopies begin(PalettedContainer<?> container, Runnable duringCopy) {
        check(current == null, "the copies of another container are interrupted");
        InterruptedCopies interrupted = new InterruptedCopies(container, duringCopy);
        current = interrupted;
        return interrupted;
    }

    /** Any thread, in each copy of any container. */
    public static void interrupt(PalettedContainer<?> source) {
        InterruptedCopies interrupted = current;
        if (interrupted != null && interrupted.container == source) {
            interrupted.duringCopy.run();
        }
    }

    @Override
    public void close() {
        current = null;
    }
}
