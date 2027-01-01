package com.synsenetwork.vanadium.save;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * One flushed save of the whole server, from the copies to the last write. The server thread asks it every now and then
 * and never waits in it. A part that fails doesn't keep the others from the disk, and the flush ends with all of them.
 *
 * <p>Knows nothing of Minecraft, so that the order and the failures can be tested without it. Server thread.
 */
final class WorldFlush {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private static final class Progress {
        private final FlushPart part;

        /** Null until everything is copied. */
        private @Nullable CompletableFuture<?> writes;
        private boolean hasEnded;
        private boolean hasFailed;

        private Progress(FlushPart part) {
            this.part = part;
        }
    }

    private final List<Progress> parts = new ArrayList<>();

    WorldFlush(List<FlushPart> parts) {
        for (FlushPart part : parts) {
            this.parts.add(new Progress(part));
        }
    }

    /** Takes the copies. */
    void begin() {
        for (Progress progress : this.parts) {
            try {
                progress.part.begin();
            } catch (RuntimeException e) {
                fail(progress, e);
            }
        }
    }

    /**
     * Gets on with what is possible by now.
     *
     * @param deadlineNanos of {@link System#nanoTime}, for what still has to be copied
     * @return whether the flush has ended
     */
    boolean advance(long deadlineNanos) {
        boolean hasEnded = true;
        for (Progress progress : this.parts) {
            if (!progress.hasEnded) {
                advance(progress, deadlineNanos);
                hasEnded &= progress.hasEnded;
            }
        }
        return hasEnded;
    }

    private static void advance(Progress progress, long deadlineNanos) {
        try {
            if (progress.writes == null && progress.part.copyRest(deadlineNanos)) {
                progress.writes = progress.part.finishWrites();
            }
            if (progress.writes != null && progress.writes.isDone()) {
                progress.writes.join();
                progress.hasEnded = true;
            }
        } catch (RuntimeException e) {
            fail(progress, e);
        }
    }

    private static void fail(Progress progress, RuntimeException failure) {
        progress.hasEnded = true;
        progress.hasFailed = true;
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause()
                : failure;
        LOGGER.error("The flushed save could not write everything to the disk: {}", progress.part.name(), cause);
    }

    /** The names of the parts that have not ended. */
    List<String> unfinished() {
        return this.parts.stream().filter(progress -> !progress.hasEnded).map(progress -> progress.part.name())
                .toList();
    }

    /** The names of the parts that have failed so far. */
    List<String> failed() {
        return this.parts.stream().filter(progress -> progress.hasFailed).map(progress -> progress.part.name())
                .toList();
    }
}
