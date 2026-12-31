package com.synsenetwork.vanadium.gradle;

import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.logging.Logging;
import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.StandardOpenOption;

/**
 * This build's turn to run live servers. One server runs at a time on the machine, whichever worktree or clone it
 * belongs to: two would take each other's memory and spoil each other's measurements. The turn ends with the build, or
 * with the process that has it. A server holds a part of the lock itself ({@code LiveServer.takeTurn}), since it can
 * outlive its build.
 */
public abstract class LiveServerTurn implements BuildService<LiveServerTurn.Parameters>, AutoCloseable {
    /** The bytes of the lock file that a build and its server lock. */
    private static final long BUILD_PART = 0;
    private static final long SERVER_PART = 1;

    /** Where the turn is kept. */
    public interface Parameters extends BuildServiceParameters {
        RegularFileProperty getLockFile();
    }

    /** Null until the turn has come. */
    private @Nullable FileChannel channel;

    /** Any thread of the build; one that has the turn already goes on. */
    public synchronized void await() {
        if (this.channel != null) {
            return;
        }

        try {
            this.channel = FileChannel.open(this.getParameters().getLockFile().get().getAsFile().toPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock(this.channel, BUILD_PART);
            lock(this.channel, SERVER_PART).release();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static FileLock lock(FileChannel channel, long part) throws IOException {
        FileLock free = channel.tryLock(part, 1, false);
        if (free != null) {
            return free;
        }

        Logging.getLogger(LiveServerTurn.class)
                .lifecycle("Another live server is running; waiting until it has finished");
        return channel.lock(part, 1, false);
    }

    @Override
    public void close() throws IOException {
        if (this.channel != null) {
            this.channel.close();
        }
    }
}
