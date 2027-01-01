package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.SaveListener;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.save.LevelFile;
import com.synsenetwork.vanadium.save.LevelFileAccess;
import com.synsenetwork.vanadium.save.LevelFileGate;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Saves as an autosave does them while {@code level.dat} can't be written: the server ticks on, later saves don't pile
 * up, and {@code /save-all flush} only reports its end once the file has what it copied. A failed write fails a flushed
 * save and is made up for without another one. A server that stops has written its last state. The game time in the
 * file tells the saves apart. Minecraft's own changes leave a file alone that is older than the last save, or whose
 * world is unlocked.
 */
final class LevelFileChecks {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** More than the steps take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 60;

    private static final Field STORAGE = Reflection.field(MinecraftServer.class, "storageSource");

    /** Returned for a file that isn't there, as in the middle of its replacement. */
    private static final long MISSING = -1;

    /** Holds the writes until they are released, and then may fail them. */
    private static final class HeldWrites implements LevelFileGate {
        private final CountDownLatch released = new CountDownLatch(1);
        private final AtomicInteger begun = new AtomicInteger();
        private final Set<Thread> writers = ConcurrentHashMap.newKeySet();
        private volatile boolean failing;

        @Override
        public void beforeWrite() throws IOException {
            this.writers.add(Thread.currentThread());
            this.begun.incrementAndGet();
            try {
                if (!this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS)) {
                    throw new IOException("the held write was not released");
                }
            } catch (InterruptedException e) {
                throw new IOException("the held write was interrupted", e);
            }
            if (this.failing) {
                throw new IOException("the checks fail this write");
            }
        }
    }

    private final MinecraftServer server;
    private final HeldWrites gate = new HeldWrites();
    private SaveListener listener = new SaveListener();

    /** The game time at the first save while the file is held. */
    private long firstTime;

    /** The game time at the newest save that is checked. */
    private long savedTime;
    private boolean finished;

    LevelFileChecks(MinecraftServer server) {
        this.server = server;
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.beginStop());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.checkStopped());
    }

    void schedule(TickedChecks checks) {
        this.scheduleHeld(checks);
        this.scheduleFailure(checks);
    }

    private void scheduleHeld(TickedChecks checks) {
        checks.then("level.dat: put an earlier save on the disk", () -> {
            check(this.server.saveEverything(true, true, false), "the earlier save failed");
            check(this.timeOnDisk() == this.gameTime(), "the flushed save returned before level.dat was written");
        });
        checks.then("level.dat: save while the file is held", () -> {
            this.file().setGate(this.gate);
            this.firstTime = this.saveWithoutFlush();
        });
        checks.await("level.dat: the game goes on meanwhile", LIMIT,
                () -> this.gate.begun.get() == 1 && this.gameTime() > this.firstTime);
        checks.then("level.dat: a later save doesn't wait, either", this::saveWithoutFlush);
        checks.then("level.dat: give the command for a flushed save", () -> {
            this.savedTime = this.gameTime();
            this.listener = SaveListener.run(this.server, SaveListener.FLUSH);
        });
        checks.await("level.dat: the game goes on during the flushed save", LIMIT, () -> {
            check(this.listener.end() == null, "the save ended before level.dat was written");
            return this.gameTime() > this.savedTime;
        });
        checks.then("level.dat: let the file go", () -> {
            check(this.listener.end() == null, "the save ended before level.dat was written");
            check(this.gate.begun.get() == 1, "more than one write has begun while the file was held");
            check(this.timeOnDisk() < this.savedTime, "the held write has changed the file");
            this.gate.released.countDown();
        });
        checks.await("level.dat: the flushed save reports its end", LIMIT, () -> this.listener.hasSucceeded());
        // An autosave may be replacing the file at this moment.
        checks.await("level.dat: the flushed save is in the file", LIMIT, () -> this.timeOnDisk() >= this.savedTime);
    }

    private void scheduleFailure(TickedChecks checks) {
        checks.then("level.dat: a failed write fails the flushed save", () -> {
            check(this.file().flush(), "an earlier save could not be written");
            long before = this.timeOnDisk();
            this.gate.failing = true;
            this.savedTime = this.gameTime();
            check(!this.server.saveEverything(true, true, false), "the save did not report the failed write");
            check(this.timeOnDisk() == before, "the failed write has changed the file");
        });
        checks.then("level.dat: Minecraft doesn't change the older file", this::checkOlderFileStays);
        checks.then("level.dat: the failed content is still there", () -> {
            this.gate.failing = false;
            check(this.file().flush(), "the content could not be written");
            check(this.timeOnDisk() >= this.savedTime, "the failed content was lost");
            check(!this.gate.writers.contains(Thread.currentThread()), "the server thread wrote level.dat");
            this.checkNoTemporaryFiles();
            this.finished = true;
        });
    }

    /** The content that could not be written would be missing in what comes of it. */
    private void checkOlderFileStays() {
        long before = this.timeOnDisk();
        boolean refused = false;
        try {
            this.storage().renameLevel("changed by the checks");
        } catch (IOException _) {
            refused = true;
        }
        check(refused, "the world was renamed in an older level.dat");
        check(!this.storage().restoreLevelDataFromOld(), "level.dat was restored while newer content was unsaved");
        check(this.timeOnDisk() == before, "a refused change has changed the file");
    }

    /** As an autosave does it. Returns the game time that it saves. */
    private long saveWithoutFlush() {
        long time = this.gameTime();
        this.server.saveEverything(true, false, false);
        return time;
    }

    private long gameTime() {
        return this.server.getWorldData().overworldData().getGameTime();
    }

    private LevelFile file() {
        return Objects.requireNonNull(LevelFileAccess.of(this.server), "the server has no level.dat");
    }

    private LevelStorageSource.LevelStorageAccess storage() {
        return Reflection.get(STORAGE, this.server);
    }

    /** Looks at the file itself, without Vanadium. */
    private long timeOnDisk() {
        try {
            return NbtIo.readCompressed(this.server.getWorldPath(LevelResource.LEVEL_DATA_FILE),
                    NbtAccounter.unlimitedHeap()).getCompoundOrEmpty("Data").getLongOr("Time", MISSING);
        } catch (NoSuchFileException _) {
            return MISSING;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Minecraft's have a number in the middle of the name. */
    private void checkNoTemporaryFiles() {
        try (Stream<Path> files = Files.list(this.server.getWorldPath(LevelResource.ROOT))) {
            List<String> temporary = files.map(file -> file.getFileName().toString())
                    .filter(name -> name.matches("level\\d+\\.dat")).toList();
            check(temporary.isEmpty(), () -> "there are files left: " + temporary);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The held write may not keep the server from stopping after a failure. */
    private void beginStop() {
        this.gate.released.countDown();
        this.gate.failing = false;
        this.savedTime = this.gameTime();
    }

    private void checkStopped() {
        if (this.finished) {
            check(LevelFileAccess.of(this.server) == null, "the stopped server has not closed level.dat");
            check(this.timeOnDisk() >= this.savedTime, "the stopped server has not written level.dat");
            this.checkRefusedOnceUnlocked(() -> this.storage().saveDataTag(this.server.getWorldData()));
            this.checkRefusedOnceUnlocked(() -> this.storage().restoreLevelDataFromOld());
            this.checkNoTemporaryFiles();
        }
    }

    /** Another server may have the world by then. */
    private void checkRefusedOnceUnlocked(Runnable change) {
        long before = this.timeOnDisk();
        boolean refused = false;
        try {
            change.run();
        } catch (IllegalStateException _) {
            refused = true;
        }
        check(refused, "level.dat was changed after the world was unlocked");
        check(this.timeOnDisk() == before, "a refused change has changed the file");
    }
}
