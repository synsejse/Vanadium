package com.synsenetwork.vanadium.playerfile;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Holds or fails the writes of one player or file, and notes all of them. Any thread. */
final class TestGate implements PlayerFileGate {
    /** More than the checks take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** @param prefix of the files whose writes are held until {@link #release}. Empty for all files */
    private record Hold(String prefix, CountDownLatch entered, CountDownLatch released) {
    }

    private final Queue<Path> writes = new ConcurrentLinkedQueue<>();
    private volatile @Nullable Hold hold;
    private volatile @Nullable String failingPrefix;

    @Override
    public void beforeWrite(Path file) throws IOException {
        this.writes.add(file);
        String name = file.getFileName().toString();
        Hold current = this.hold;
        if (current != null && name.startsWith(current.prefix)) {
            current.entered.countDown();
            awaitRelease(current.released);
        }

        String failing = this.failingPrefix;
        if (failing != null && name.startsWith(failing)) {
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

    /** Holds the writes of one player that begin from now on. */
    void hold(UUID player) {
        this.holdFiles(player.toString());
    }

    /** Holds the writes that begin from now on of files whose names begin like this. */
    void holdFiles(String prefix) {
        this.hold = new Hold(prefix, new CountDownLatch(1), new CountDownLatch(1));
    }

    /** Holds all writes that begin from now on. */
    void holdAll() {
        this.holdFiles("");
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
        this.failingPrefix = player == null ? null : player.toString();
    }

    /** Fails the writes from now on of files whose names begin like this. */
    void failFiles(String prefix) {
        this.failingPrefix = prefix;
    }

    /** How many writes of a file have begun. */
    int count(Path file) {
        Path key = file.toAbsolutePath().normalize();
        return (int) this.writes.stream().filter(key::equals).count();
    }
}
