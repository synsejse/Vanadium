package com.synsenetwork.vanadium.live;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.synsenetwork.vanadium.VanadiumServer;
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
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/** What every live fixture does around its own work: takes its turn, records if asked to, and ends the run. */
public final class LiveServer {
    /**
     * The byte of the lock that belongs to the server; {@code LiveServerTurn} locks the one before it for the build.
     */
    private static final long SERVER_PART = 1;
    private static final Duration MAX_STOP_TIME = Duration.ofMinutes(1);
    private static final Duration MONITOR_THRESHOLD = Duration.ofNanos(100_000);
    private static final int SETTLE_TICKS = 20;

    /** A run only counts as passed after a few real ticks, a flushed save and vanilla's own shutdown. */
    private static final class Ending {
        private final MinecraftServer server;
        private final String mode;
        private final int settleTicks;
        private int ticks;
        private boolean saved;

        /** When the server was told to stop, by {@code nanoTime}. */
        private long haltedNanos;

        Ending(MinecraftServer server, String mode, int settleTicks) {
            this.server = server;
            this.mode = mode;
            this.settleTicks = settleTicks;
        }

        void endTick(MinecraftServer current) {
            if (current != this.server || ++this.ticks != this.settleTicks) {
                return;
            }

            long start = System.nanoTime();
            this.server.saveEverything(false, true, true);
            this.saved = true;
            this.haltedNanos = System.nanoTime();
            System.out.println("LIVE_SAVE_DONE elapsedMs=" + (this.haltedNanos - start) / 1_000_000);
            this.server.halt(false);
        }

        void stopped(MinecraftServer current) {
            if (current != this.server || !this.saved) {
                return;
            }

            // Between the two lies vanilla's shutdown, including its own final save.
            System.out.println("LIVE_STOP_DONE elapsedMs=" + (System.nanoTime() - this.haltedNanos) / 1_000_000);
            try {
                Files.writeString(Path.of("vanadium-live-passed.txt"), this.mode);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** Holds the lock for as long as the process lives: a channel that nobody refers to is closed. */
    private static @Nullable FileChannel turn;

    private LiveServer() {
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

    /** Takes the turn and records the whole run, if that is asked for. */
    public static void start() {
        takeTurn();
        if (!Boolean.getBoolean("vanadium.live.jfr")) {
            return;
        }

        Recording recording = recording();
        recording.start();
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            recording.stop();
            try (recording) {
                recording.dump(Path.of("live.jfr"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** The JFR settings of the live runs: the profile's, with a finer eye on monitors, parked threads and stacks. */
    public static Recording recording() {
        try {
            Recording recording = new Recording(Configuration.getConfiguration("profile"));
            recording.enable("jdk.JavaMonitorEnter").withThreshold(MONITOR_THRESHOLD);
            recording.enable("jdk.ThreadPark").withThreshold(MONITOR_THRESHOLD);
            recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(5));
            return recording;
        } catch (IOException | ParseException e) {
            throw new IllegalStateException("The JDK's profile settings for JFR can't be read", e);
        }
    }

    /** The running server's Vanadium. */
    public static VanadiumServer vanadium() {
        return Objects.requireNonNull(VanadiumServer.instance(), "no server is running");
    }

    /** Runs a command as the server itself and returns its result, which is 0 for a game rule that is false. */
    public static int runCommand(MinecraftServer server, String command) {
        try {
            return server.getCommands().getDispatcher().execute(command, server.createCommandSourceStack());
        } catch (CommandSyntaxException e) {
            throw new IllegalStateException("/" + command, e);
        }
    }

    public static void finish(MinecraftServer server, String mode) {
        finish(server, mode, SETTLE_TICKS);
    }

    /** Ends a run that has passed, after so many more ticks. */
    public static void finish(MinecraftServer server, String mode, int settleTicks) {
        check(mode.equals(System.getProperty("vanadium.live.mode")), "this is no run of " + mode);
        check(runCommand(server, "vanadium status") == 1, "Vanadium status command was not registered or failed");

        Ending ending = new Ending(server, mode, settleTicks);
        ServerTickEvents.END_SERVER_TICK.register(ending::endTick);
        ServerLifecycleEvents.SERVER_STOPPED.register(ending::stopped);
    }
}
