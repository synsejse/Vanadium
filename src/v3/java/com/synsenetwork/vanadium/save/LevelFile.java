package com.synsenetwork.vanadium.save;

import com.google.common.util.concurrent.Uninterruptibles;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.storage.LevelStorageSource.LevelDirectory;
import net.minecraft.world.level.storage.WorldData;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Writes the {@code level.dat} of one server in the background, and looks after each write whether the disk is almost
 * full. A save hands over a copy and returns.
 *
 * <p>One step has the file at a time: a write in the background, or {@link #runInOrder Minecraft's own access} on the
 * thread that asks for it. The others follow in the order they came. A save replaces the content that waits at the
 * end, so without such accesses there are at most two: the newest and the one that is being written. Content that
 * could not be written stays, and is tried again by {@link #flush}, {@link #close} and the next access unless a later
 * save has replaced it.
 *
 * <p>It never calls the server, which asks for {@link #takeSpaceWarning} in its ticks. So nothing of a write that ends
 * late gets to a server that has stopped.
 *
 * <p>The world that a server runs owns it. Any thread. The state is immutable and replaced in one step, so there is no
 * lock to hold. Whoever makes a step the first one starts it, and whoever ends a step starts the next. Only
 * {@link #save} never waits for the disk.
 */
public final class LevelFile implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Between two messages about what a thread waits for. */
    private static final long REPORT_SECONDS = 10;

    /** What has the file for a while. */
    private sealed interface Step {
    }

    /**
     * A write in the background.
     *
     * @param root nobody changes it any more
     * @param done completed once this or newer content is in the file, or with why it could not be written
     */
    private record Content(CompoundTag root, CompletableFuture<Void> done) implements Step {
    }

    /**
     * Minecraft's own access.
     *
     * @param thread waits for its beginning, and then has the file
     * @param begun  completed once the file is the thread's
     */
    private record Access(Thread thread, CompletableFuture<Void> begun) implements Step {
    }

    /**
     * @param steps     the first one has the file. Empty if nobody has it
     * @param unwritten content whose write has failed, or null. Never there together with a {@link Content} step
     * @param hasFailed whether the last write has failed, so that the file is older than what was saved. Only the end
     *                  of a write changes it, and {@link #close} once it gives the content up
     * @param closed    whether {@link #close} has begun
     */
    private record State(List<Step> steps, @Nullable CompoundTag unwritten, boolean hasFailed, boolean closed) {
        /** Null if no write is queued or running. */
        private @Nullable Content newestContent() {
            for (int i = this.steps.size() - 1; i >= 0; i--) {
                if (this.steps.get(i) instanceof Content content) {
                    return content;
                }
            }
            return null;
        }
    }

    private final LevelDirectory folder;
    private final BooleanSupplier isSpaceLow;
    private final Executor threads;
    private final AtomicReference<State> state = new AtomicReference<>(new State(List.of(), null, false, false));

    /** Completed once {@link #close} has written what it could. */
    private final CompletableFuture<Void> closeEnd = new CompletableFuture<>();
    private volatile LevelFileGate gate = LevelFileGate.OPEN;

    /** Whether the disk was almost full after a write, and the server hasn't heard of it. */
    private volatile boolean spaceLow;

    /**
     * @param isSpaceLow asks the disk, on the thread that writes
     * @param threads    must not run a task in the thread that hands it over
     */
    public LevelFile(LevelDirectory folder, BooleanSupplier isSpaceLow, Executor threads) {
        this.folder = folder;
        this.isSpaceLow = isSpaceLow;
        this.threads = threads;
    }

    /** For tests, which hold or fail writes with it. */
    public void setGate(LevelFileGate gate) {
        this.gate = gate;
    }

    /**
     * Copies and saves what Minecraft has in the file. Server thread.
     *
     * @param player who runs the server in their own game, or null
     * @return as {@link #save(CompoundTag)}
     */
    public CompletableFuture<Void> save(WorldData data, @Nullable UUID player) {
        CompoundTag root = new CompoundTag();
        root.put("Data", data.createTag(player));
        return this.save(root);
    }

    /**
     * Never waits.
     *
     * @param root nobody may change it any more
     * @return done once the device has this content or newer one. Fails if it is not in the file, also if no thread
     *         takes the write. What is attached to it may run on the thread that writes, and must not wait for the file
     */
    public CompletableFuture<Void> save(CompoundTag root) {
        CompletableFuture<Void> done = this.addContent(root);
        if (done == null) {
            throw new IllegalStateException(this.folder.dataFile() + " is closed");
        }
        return done;
    }

    /** Returns the end of the content's write, or null if the file is closed. */
    private @Nullable CompletableFuture<Void> addContent(CompoundTag root) {
        while (true) {
            State current = this.state.get();
            if (current.closed) {
                return null;
            }

            List<Step> steps = new ArrayList<>(current.steps);
            CompletableFuture<Void> done = new CompletableFuture<>();
            // The first one is being written already.
            if (steps.size() > 1 && steps.getLast() instanceof Content waiting) {
                steps.removeLast();
                done = waiting.done;
            }
            steps.add(new Content(root, done));
            if (this.replaceSteps(current, steps)) {
                return done;
            }
        }
    }

    /**
     * For Minecraft's own method, which returns once the file is written. Once the file is closed, that method writes
     * it by itself, after everything that was saved before.
     *
     * @param root     the caller may change it afterwards
     * @param original writes the file on this thread
     */
    public void saveDirectly(CompoundTag root, Supplier<Void> original) {
        if (this.hasAccess()) {
            original.get();
            return;
        }

        CompletableFuture<Void> done = this.addContent(root.copy());
        if (done == null) {
            this.runInOrder(original);
        } else {
            this.await(done);
        }
    }

    /**
     * Runs Minecraft's own access to the file on this thread, after what was saved before and while nobody else has the
     * file. It may contain others. Waits for its turn, and for the end of a {@link #close} that has begun.
     */
    public <T> T runInOrder(Supplier<T> access) {
        if (this.hasAccess()) {
            return access.get();
        }
        if (this.state.get().closed) {
            // Content that failed may have to be tried again first.
            this.await(this.closeEnd);
        }

        this.await(this.addAccess());
        try {
            return access.get();
        } finally {
            this.start(this.endAccess());
        }
    }

    /**
     * As {@link #runInOrder}, for an access that builds on what is in the file. It doesn't run if the last write before
     * it has failed: the file is older than what was saved then. That content stays and is tried again later. Saves
     * that come after this call don't count, because they are written after the access.
     *
     * @param access returns whether it has succeeded
     * @return false if the access didn't run, or has failed
     */
    public boolean runIfWritten(BooleanSupplier access) {
        // No write ends while this thread has the file, so the answer holds until the access is over.
        return this.runInOrder(() -> !this.state.get().hasFailed && access.getAsBoolean());
    }

    /** Whether this thread is in {@link #runInOrder}. */
    private boolean hasAccess() {
        List<Step> steps = this.state.get().steps;
        return !steps.isEmpty() && steps.getFirst() instanceof Access access
                && access.thread == Thread.currentThread();
    }

    /** Returns the access's beginning. Content that could not be written is tried again before it. */
    private CompletableFuture<Void> addAccess() {
        Access access = new Access(Thread.currentThread(), new CompletableFuture<>());
        while (true) {
            State current = this.state.get();
            List<Step> steps = new ArrayList<>(current.steps);
            if (current.unwritten != null) {
                steps.add(new Content(current.unwritten, new CompletableFuture<>()));
            }
            steps.add(access);
            if (this.replaceSteps(current, steps)) {
                return access.begun;
            }
        }
    }

    /** Returns the end of the newest content's write. Content that could not be written is tried again. */
    private CompletableFuture<Void> writeNewest() {
        while (true) {
            State current = this.state.get();
            Content newest = current.newestContent();
            if (newest != null) {
                return newest.done;
            }
            if (current.unwritten == null) {
                return CompletableFuture.completedFuture(null);
            }

            Content again = new Content(current.unwritten, new CompletableFuture<>());
            List<Step> steps = new ArrayList<>(current.steps);
            steps.add(again);
            if (this.replaceSteps(current, steps)) {
                return again.done;
            }
        }
    }

    /**
     * Starts the first step if nobody had the file.
     *
     * @param steps have the unwritten content, or newer one
     * @return false if the state isn't the current one any more
     */
    private boolean replaceSteps(State current, List<Step> steps) {
        State next = new State(List.copyOf(steps), null, current.hasFailed, current.closed);
        if (!this.state.compareAndSet(current, next)) {
            return false;
        }
        if (current.steps.isEmpty()) {
            this.start(next.steps.getFirst());
        }
        return true;
    }

    /** @param first has the file, or null if nobody is left who wants it */
    private void start(@Nullable Step first) {
        Step step = first;
        while (step instanceof Content content) {
            try {
                this.threads.execute(() -> this.writeAll(content));
                return;
            } catch (Throwable t) {
                // A write that nobody runs has failed like any other, and those behind it need the file.
                step = this.endWrite(content, t);
            }
        }
        if (step instanceof Access access) {
            access.begun.complete(null);
        }
    }

    private void writeAll(Content first) {
        Step step = first;
        while (step instanceof Content content) {
            step = this.endWrite(content, this.write(content.root));
        }
        this.start(step);
    }

    /** Returns why the content could not be written, or null. */
    private @Nullable Throwable write(CompoundTag root) {
        Throwable failure = null;
        try {
            this.gate.beforeWrite();
            LevelDataFile.write(this.folder, root);
        } catch (Throwable t) {
            failure = t;
        }

        try {
            if (this.isSpaceLow.getAsBoolean()) {
                this.spaceLow = true;
            }
        } catch (Throwable t) {
            // It says nothing about the write.
            LOGGER.warn("The free disk space for {} could not be checked", this.folder.dataFile(), t);
        }
        return failure;
    }

    /**
     * @param failure null if the write succeeded
     * @return the step that has the file next, or null
     */
    private @Nullable Step endWrite(Content content, @Nullable Throwable failure) {
        while (true) {
            State current = this.state.get();
            List<Step> rest = current.steps.subList(1, current.steps.size());
            State next = new State(List.copyOf(rest), null, failure != null, current.closed);
            Content newer = next.newestContent();
            if (failure != null && newer == null) {
                next = new State(next.steps, content.root, true, current.closed);
            }

            if (this.state.compareAndSet(current, next)) {
                this.reportEnd(content, newer, current.hasFailed, failure);
                return next.steps.isEmpty() ? null : next.steps.getFirst();
            }
        }
    }

    /** Returns the step that has the file next, or null. */
    private @Nullable Step endAccess() {
        while (true) {
            State current = this.state.get();
            List<Step> rest = List.copyOf(current.steps.subList(1, current.steps.size()));
            if (this.state.compareAndSet(current,
                    new State(rest, current.unwritten, current.hasFailed, current.closed))) {
                return rest.isEmpty() ? null : rest.getFirst();
            }
        }
    }

    /** @param failure null if the write succeeded */
    private void reportEnd(Content content, @Nullable Content newer, boolean hadFailed, @Nullable Throwable failure) {
        if (failure == null) {
            if (hadFailed) {
                LOGGER.info("{} has been written after a failure", this.folder.dataFile());
            }
            content.done.complete(null);
            return;
        }

        if (newer == null) {
            LOGGER.error("{} could not be written. Its content is kept in memory until the next save",
                    this.folder.dataFile(), failure);
            content.done.completeExceptionally(failure);
            return;
        }

        LOGGER.warn("{} could not be written. There is newer content, which is tried next", this.folder.dataFile(),
                failure);
        newer.done.whenComplete((_, newerFailure) -> {
            if (newerFailure == null) {
                content.done.complete(null);
            } else {
                content.done.completeExceptionally(newerFailure);
            }
        });
    }

    /**
     * Waits until everything that was saved before is on the disk. Content that could not be written is tried again.
     *
     * @return false if it isn't. The log has the reason, and the content stays in memory
     */
    public boolean flush() {
        return this.await(this.writeNewest());
    }

    /** Returns false if it ended with a failure. */
    private boolean await(CompletableFuture<Void> end) {
        while (true) {
            try {
                Uninterruptibles.getUninterruptibly(end, REPORT_SECONDS, TimeUnit.SECONDS);
                return true;
            } catch (ExecutionException e) {
                return false;
            } catch (TimeoutException e) {
                LOGGER.warn("The server waits for {} to be written", this.folder.dataFile());
            }
        }
    }

    /**
     * Writes what was saved, however long that takes, and then leaves the file to Minecraft. Called before the server
     * gives up the world. Calling it again only waits for the first call's end.
     */
    @Override
    public void close() {
        if (!this.beginClose()) {
            this.await(this.closeEnd);
            return;
        }

        try {
            // What fails gets one more try, because nobody else tries it later.
            if (!this.flush() && !this.flush()) {
                LOGGER.error("The server stops and {} could not be written. Its newest content is lost",
                        this.folder.dataFile());
                this.dropUnwritten();
            }
        } finally {
            this.closeEnd.complete(null);
        }
    }

    /** Returns false if another call has begun before. */
    private boolean beginClose() {
        State before = this.state.getAndUpdate(
                current -> new State(current.steps, current.unwritten, current.hasFailed, true));
        return !before.closed;
    }

    /** What Minecraft writes from now on is newer, and until then nothing is newer than the file. */
    private void dropUnwritten() {
        this.state.updateAndGet(current -> new State(current.steps, null, false, current.closed));
    }

    /** Whether {@link #close} has begun. Its last writes may still run. */
    public boolean isClosed() {
        return this.state.get().closed;
    }

    /** Whether the disk was almost full after a write since the last call. One thread at a time. */
    public boolean takeSpaceWarning() {
        if (!this.spaceLow) {
            return false;
        }
        this.spaceLow = false;
        return true;
    }
}
