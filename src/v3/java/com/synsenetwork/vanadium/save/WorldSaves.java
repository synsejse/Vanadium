package com.synsenetwork.vanadium.save;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Runs {@code /save-all flush} while the server goes on ticking. The command copies the world and returns. Who gave it
 * hears of the result once everything is on the disk, or of what isn't.
 *
 * <p>There is one at a time. Another save command is refused meanwhile, and an autosave waits for the end. So do the
 * saves that the management server is asked for, which begin in their order and whose clients are answered at the end.
 * Whoever calls {@code MinecraftServer.saveEverything} for a flushed save still gets one that waits, as does a server
 * that stops.
 *
 * <p>The server owns it. Server thread, except for what {@link #newestReport} returns.
 */
public final class WorldSaves {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private static final SimpleCommandExceptionType ERROR_RUNNING = new SimpleCommandExceptionType(Component.literal(
            "A flushed save is still running. Nothing else was saved. Try again once it has reported its end"));

    private static final SimpleCommandExceptionType ERROR_STOPPING = new SimpleCommandExceptionType(Component.literal(
            "The server is stopping and saves everything by itself. No other save was started"));

    /** Per tick, for chunks that could not be copied at once. Chosen, not measured. */
    private static final long COPY_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    /** Between two messages about what a flush waits for. */
    private static final long WARNING_NANOS = TimeUnit.SECONDS.toNanos(10);

    /** As Minecraft's own event loops do while they wait. */
    private static final long PARK_NANOS = 100_000;

    /**
     * Of the requested saves that have not begun. A connection waits for its own, but a client can leave and come back
     * with another one. Chosen, not measured.
     */
    private static final int MAX_REQUESTED = 16;

    private static final class Running {
        private final WorldFlush flush;

        /** Gets the names of the parts that are not on the disk. */
        private final Consumer<List<String>> onEnd;
        private final long startNanos = System.nanoTime();
        private long lastWarningNanos = this.startNanos;

        private Running(WorldFlush flush, Consumer<List<String>> onEnd) {
            this.flush = flush;
            this.onEnd = onEnd;
        }
    }

    /**
     * A save for the management server that has not begun.
     *
     * @param saved done at its end
     */
    private record Requested(boolean flush, CompletableFuture<Boolean> saved) {
    }

    private final MinecraftServer server;
    private final LevelStorageAccess storage;

    private @Nullable Running running;

    /** Oldest first, at most {@link #MAX_REQUESTED}. Empty unless a flushed save is running. */
    private final Queue<Requested> requested = new ArrayDeque<>();
    private @Nullable CompletableFuture<String> newestReport;
    private boolean autosavePostponed;

    public WorldSaves(MinecraftServer server, LevelStorageAccess storage) {
        this.server = server;
        this.storage = storage;
    }

    /** @throws CommandSyntaxException for the admin if a flushed save is running */
    public void requireIdle() throws CommandSyntaxException {
        if (this.running != null) {
            throw ERROR_RUNNING.create();
        }
    }

    /**
     * Copies everything, also of levels with {@code /save-off}, and leaves the rest to {@link #tick}.
     *
     * @param source hears that it has begun, and how it has ended
     * @throws CommandSyntaxException if a flushed save is running, or the server has stopped
     */
    public void startFlush(CommandSourceStack source) throws CommandSyntaxException {
        // A server that has stopped runs a command on the thread it comes from, and nobody would end the save.
        if (!this.server.isSameThread()) {
            throw ERROR_STOPPING.create();
        }
        this.requireIdle();

        source.sendSuccess(() -> Component.translatable("commands.save.saving"), false);
        CompletableFuture<String> report = new CompletableFuture<>();
        this.begin(failed -> tellEnd(source, failed, report));
        this.newestReport = report;
    }

    private static void tellEnd(CommandSourceStack source, List<String> failed, CompletableFuture<String> report) {
        Component message = failed.isEmpty() ? Component.translatable("commands.save.success")
                : Component.translatable("commands.save.failed").append(" Not everything is on the disk: "
                        + String.join(", ", failed) + ". The log has the reasons");
        try {
            if (failed.isEmpty()) {
                source.sendSuccess(() -> message, true);
            } else {
                source.sendFailure(message);
            }
        } finally {
            // An RCON client waits for it.
            report.complete(message.getString());
        }
    }

    /**
     * A save of everything for the management server, also of levels with {@code /save-off}. It begins at once, or
     * after the flushed save that is running and those requested before.
     *
     * @param flush whether it ends once everything is on the disk, and not once the writes are scheduled
     * @return done at the end of the save: whether everything was saved. False at once if too many saves wait or the
     *         server has stopped. Fails if the save could not be started
     */
    public CompletableFuture<Boolean> request(boolean flush) {
        // As for a command.
        if (!this.server.isSameThread()) {
            LOGGER.warn("The management server was asked for a save after the server had stopped. It was not started. "
                    + "The server saves everything by itself");
            return CompletableFuture.completedFuture(false);
        }

        if (this.requested.size() >= MAX_REQUESTED) {
            LOGGER.warn("The management server was asked for a save while {} others waited for a flushed save to end. "
                    + "It was not started", MAX_REQUESTED);
            return CompletableFuture.completedFuture(false);
        }

        Requested request = new Requested(flush, new CompletableFuture<>());
        this.requested.add(request);
        this.startRequested();
        return request.saved;
    }

    /** Starts requested saves until one has to go on in later ticks. */
    private void startRequested() {
        while (this.running == null && !this.requested.isEmpty()) {
            Requested next = this.requested.remove();
            try {
                if (next.flush) {
                    this.begin(failed -> next.saved.complete(failed.isEmpty()));
                } else {
                    next.saved.complete(this.server.saveEverything(true, false, true));
                }
            } catch (RuntimeException e) {
                LOGGER.error("The save that the management server was asked for could not be started", e);
                next.saved.completeExceptionally(e);
            }
        }
    }

    private void begin(Consumer<List<String>> onEnd) {
        this.server.notificationManager().serverSaveStarted();
        WorldFlush flush = new WorldFlush(this.parts());
        flush.begin();
        this.running = new Running(flush, onEnd);
    }

    private List<FlushPart> parts() {
        List<FlushPart> parts = new ArrayList<>();
        parts.add(new PlayerCopies(this.server.getPlayerList(),
                ((PlayerFilesAccess) this.server).vanadium$playerFiles()));
        for (ServerLevel level : this.server.getAllLevels()) {
            String name = level.dimension().identifier().toString();
            parts.add(new SavedDataCopies("the data of " + name, level.getDataStorage()));
            parts.add(new ChunkCopies("the chunks of " + name, level));
            parts.add(new EntityCopies("the entities of " + name, level));
        }
        parts.add(new LevelDataCopy(this.server, this.storage));
        parts.add(new SavedDataCopies("the data of the server", this.server.getDataStorage(),
                this.server.getScoreboard()));
        return parts;
    }

    /** At the end of each tick, also of a server that pauses because it is empty. */
    public void tick() {
        Running current = this.running;
        if (current == null) {
            return;
        }

        if (current.flush.advance(System.nanoTime() + COPY_NANOS)) {
            this.end(current);
            return;
        }

        long now = System.nanoTime();
        if (now - current.lastWarningNanos >= WARNING_NANOS) {
            current.lastWarningNanos = now;
            LOGGER.warn("A flushed save has been running for {} s. It waits for {}",
                    TimeUnit.NANOSECONDS.toSeconds(now - current.startNanos),
                    String.join(", ", current.flush.unfinished()));
        }
    }

    private void end(Running ended) {
        this.running = null;
        List<String> failed = ended.flush.failed();
        try {
            if (failed.isEmpty()) {
                this.server.notificationManager().serverSaveCompleted();
            }
        } finally {
            ended.onEnd.accept(failed);
        }
        this.startRequested();
    }

    /**
     * Waits for the flushed save that is running, if there is one, and for the requested ones. Only for who has to wait
     * anyway: a server that stops, a level that closes and a flushed save that is neither the command's nor requested.
     */
    public void finish() {
        while (this.running != null) {
            this.tick();
            if (this.running != null && !this.runChunkTasks()) {
                LockSupport.parkNanos("waiting for a flushed save", PARK_NANOS);
            }
        }
    }

    /**
     * Answers everybody who still waits for a save, when nothing will end it any more. That is so only if the server
     * failed to stop properly. The threads of RCON's clients have to end, and the server waits for them.
     */
    public void abandon() {
        for (Requested request : this.requested) {
            request.saved.complete(false);
        }
        this.requested.clear();

        Running current = this.running;
        if (current == null) {
            return;
        }
        this.running = null;
        List<String> missing = new ArrayList<>(current.flush.failed());
        missing.addAll(current.flush.unfinished());
        LOGGER.error("The server exits before a flushed save has ended. These may not be on the disk: {}",
                String.join(", ", missing));
        try {
            current.onEnd.accept(missing);
        } catch (RuntimeException e) {
            // The server still has its threads and connections to end.
            LOGGER.error("Who gave the command could not be told that the save has not ended", e);
        }
    }

    /** What chunks need before they can be copied. Not the server's other tasks, which could be commands. */
    private boolean runChunkTasks() {
        boolean hasRun = false;
        for (ServerLevel level : this.server.getAllLevels()) {
            hasRun |= level.getChunkSource().pollTask();
        }
        return hasRun;
    }

    /** Returns whether an autosave has to wait for the running save. */
    public boolean postponeAutosave() {
        if (this.running == null) {
            return false;
        }
        this.autosavePostponed = true;
        return true;
    }

    /** Returns whether an autosave was postponed and can run by now. Then it is up to the caller. */
    public boolean takePostponedAutosave() {
        if (this.running != null || !this.autosavePostponed) {
            return false;
        }
        this.autosavePostponed = false;
        return true;
    }

    /**
     * What the last flushed save that a command has started tells its source at the end, or null if there was none. It
     * never fails. Any thread but the server's may wait for it.
     */
    public @Nullable CompletableFuture<String> newestReport() {
        return this.newestReport;
    }
}
