package com.synsenetwork.vanadium.playerfile;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Holds or fails the writes of one player, and notes those of everybody. Any thread. */
final class TestGate implements PlayerFileGate {
    /** More than the checks take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** @param player whose writes are held until {@link #release}, or null for everybody's */
    private record Hold(@Nullable UUID player, CountDownLatch entered, CountDownLatch released) {
    }

    private final Queue<Path> writes = new ConcurrentLinkedQueue<>();
    private volatile @Nullable Hold hold;
    private volatile @Nullable UUID failing;

    @Override
    public void beforeWrite(Path file) throws IOException {
        this.writes.add(file);
        Hold current = this.hold;
        if (current != null && (current.player == null || isOf(file, current.player))) {
            current.entered.countDown();
            awaitRelease(current.released);
        }

        UUID failed = this.failing;
        if (failed != null && isOf(file, failed)) {
            throw new IOException("the test fails this write");
        }
    }

    private static void awaitRelease(CountDownLatch released) throws IOException {
        try {
            if (!released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException("the held write was not released");
            }
        } catch (InterruptedException e) {
            throw new IOException("the held write was interrupted", e);
        }
    }

    private static boolean isOf(Path file, UUID player) {
        return file.getFileName().toString().startsWith(player.toString());
    }

    /** Holds the writes of one player that begin from now on. */
    void hold(UUID player) {
        this.hold = new Hold(player, new CountDownLatch(1), new CountDownLatch(1));
    }

    /** Holds all writes that begin from now on. */
    void holdAll() {
        this.hold = new Hold(null, new CountDownLatch(1), new CountDownLatch(1));
    }

    /** Whether a write that is to be held has begun. */
    boolean isHolding() {
        Hold current = this.hold;
        return current != null && current.entered.getCount() == 0;
    }

    /** Calling it again does nothing. */
    void release() {
        Hold current = this.hold;
        this.hold = null;
        if (current != null) {
            current.released.countDown();
        }
    }

    /** @param player whose writes fail from now on, or null if nobody's do */
    void fail(@Nullable UUID player) {
        this.failing = player;
    }

    /** How many writes of a file have begun. */
    int count(Path file) {
        Path key = file.toAbsolutePath().normalize();
        return (int) this.writes.stream().filter(key::equals).count();
    }
}
