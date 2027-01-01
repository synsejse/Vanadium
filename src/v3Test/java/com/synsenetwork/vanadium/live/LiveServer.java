package com.synsenetwork.vanadium.live;

import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.ParseException;
import java.time.Duration;

/** What the live suite does around its checks: takes its turn, records if asked to, and ends the run. */
public final class LiveServer {
    /**
     * The byte of the lock that belongs to the server; {@code LiveServerTurn} locks the one before it for the build.
     */
    private static final long SERVER_PART = 1;
    private static final Duration MAX_STOP_TIME = Duration.ofMinutes(1);
    private static final Duration MONITOR_THRESHOLD = Duration.ofNanos(100_000);

    /** Holds the lock for as long as the process lives: a channel that nobody refers to is closed. */
    private static @Nullable FileChannel turn;

    /** What has to hold once the server has ticked. */
    private final Runnable check;

    /** Server thread. */
    private boolean saved;

    private LiveServer(Runnable check) {
        this.check = check;
    }

    /**
     * This process's own part of the turn to run a live server on this machine, which lasts as long as the process. A
     * build that is cancelled or runs out of time gives up its part while its server may still be stopping, or hang
     * there. After a minute of that this process ends itself.
     */
    public static void takeTurn() {
        try {
            turn = FileChannel.open(Path.of(System.getProperty("vanadium.live.lock")), StandardOpenOption.WRITE);
            turn.lock(SERVER_PART, 1, false);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() ->
                Thread.ofPlatform().daemon().start(LiveServer::haltIfStuck)));
    }

    private static void haltIfStuck() {
        try {
            Thread.sleep(MAX_STOP_TIME);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        Runtime.getRuntime().halt(1);
    }

    /** Records into {@code live.jfr} until the JVM exits, so a run that fails leaves one too. */
    public static void record() {
        try {
            Recording recording = new Recording(Configuration.getConfiguration("profile"));
            recording.enable("jdk.JavaMonitorEnter").withThreshold(MONITOR_THRESHOLD);
            recording.enable("jdk.ThreadPark").withThreshold(MONITOR_THRESHOLD);
            recording.setDestination(Path.of("live.jfr"));
            recording.setDumpOnExit(true);
            recording.start();
        } catch (IOException | ParseException e) {
            throw new IllegalStateException("The recording can't be started", e);
        }
    }

    /**
     * Ends a run. It only counts once this last check has passed at the end of a real tick, and after a flushed save
     * and vanilla's own shutdown.
     */
    public static void finish(Runnable check) {
        LiveServer ending = new LiveServer(check);
        ServerTickEvents.END_SERVER_TICK.register(ending::endTick);
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> ending.stopped());
    }

    private void endTick(MinecraftServer server) {
        if (this.saved) {
            return;
        }

        this.check.run();
        this.saved = server.saveEverything(false, true, true);
        server.halt(false);
    }

    private void stopped() {
        if (!this.saved) {
            return;
        }

        try {
            Files.writeString(Path.of("vanadium-live-passed.txt"), System.getProperty("vanadium.live.mode"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
