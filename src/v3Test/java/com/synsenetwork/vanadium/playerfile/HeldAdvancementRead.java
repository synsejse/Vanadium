package com.synsenetwork.vanadium.playerfile;

import com.google.gson.JsonElement;
import com.synsenetwork.vanadium.live.Reflection;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A thread that reads a player's advancement file and gets no answer from the disk until {@link #release}. Whoever
 * else needs the file from the disk waits for it. Any thread.
 */
public final class HeldAdvancementRead {
    /** More than the checks take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 60;

    private final PendingFiles<JsonElement> texts;
    private final Path file;
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    public HeldAdvancementRead(PlayerFiles files, Path file) {
        this.texts = Reflection.get(Reflection.field(PlayerFiles.class, "texts"), files);
        this.file = file.toAbsolutePath().normalize();
    }

    /** Whether only the disk has the content. Otherwise nobody would read the file. */
    public boolean canBegin() {
        return this.texts.known(this.file) == null;
    }

    /** Called once. */
    public void begin() {
        Thread.ofPlatform().daemon().name("Held advancement read").start(() -> this.texts.load(this.file, () -> {
            this.entered.countDown();
            try {
                if (!this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS)) {
                    throw new IOException("the held read was not released");
                }
            } finally {
                // A timeout or interruption can't count as a reload that finished ahead of the read.
                this.release();
            }
            return PlayerFileFormat.readJson(this.file);
        }));
    }

    public boolean isHolding() {
        return this.entered.getCount() == 0 && this.released.getCount() > 0;
    }

    /** Calling it again does nothing. */
    public void release() {
        this.released.countDown();
    }
}
