package com.synsenetwork.vanadium.save;

import com.google.common.util.concurrent.Uninterruptibles;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.storage.LevelStorageSource.LevelDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Saves that come while an earlier one is held or has failed. Each write waits until the test ends it. */
@Timeout(60)
final class LevelFileTest {
    private static final long LIMIT_SECONDS = 30;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** One write that has begun. */
    private static final class Attempt {
        /** Whether the write may go on. If not, it fails. */
        private final CompletableFuture<Boolean> allowed = new CompletableFuture<>();

        private void pass() {
            this.allowed.complete(true);
        }

        private void fail() {
            this.allowed.complete(false);
        }
    }

    @TempDir
    private Path folder;

    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final BlockingQueue<Attempt> begun = new LinkedBlockingQueue<>();
    private final AtomicBoolean spaceLow = new AtomicBoolean();
    private final AtomicReference<Thread> spaceChecker = new AtomicReference<>();
    private LevelFile file;

    @BeforeEach
    void open() {
        this.file = new LevelFile(new LevelDirectory(this.folder), () -> {
            this.spaceChecker.set(Thread.currentThread());
            return this.spaceLow.get();
        }, this.threads);
        this.file.setGate(this::hold);
    }

    /** What a failed test has left is let go, so that no thread outlives it. */
    @AfterEach
    void stop() throws InterruptedException {
        this.file.setGate(LevelFileGate.OPEN);
        this.begun.forEach(Attempt::pass);
        this.threads.shutdownNow();
        assertTrue(this.threads.awaitTermination(LIMIT_SECONDS, TimeUnit.SECONDS), "a write has not ended");
    }

    private void hold() throws IOException {
        Attempt attempt = new Attempt();
        this.begun.add(attempt);
        boolean allowed;
        try {
            allowed = attempt.allowed.get(LIMIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IOException("the held write was not released", e);
        }
        if (!allowed) {
            throw new IOException("the test fails this write");
        }
    }

    private Attempt nextAttempt() throws InterruptedException {
        return Objects.requireNonNull(this.begun.poll(LIMIT_SECONDS, TimeUnit.SECONDS), "no write has begun");
    }

    private CompletableFuture<Void> save(int value) {
        return this.file.save(root(value));
    }

    private static CompoundTag root(int value) {
        CompoundTag data = new CompoundTag();
        data.putInt("value", value);
        CompoundTag root = new CompoundTag();
        root.put("Data", data);
        return root;
    }

    private static void awaitSuccess(CompletableFuture<?> end) throws Exception {
        end.get(LIMIT_SECONDS, TimeUnit.SECONDS);
    }

    private static void awaitFailure(CompletableFuture<?> end) {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> end.get(LIMIT_SECONDS, TimeUnit.SECONDS));
        assertEquals("the test fails this write", failure.getCause().getMessage());
    }

    private static void awaitLatch(CountDownLatch latch) {
        assertTrue(Uninterruptibles.awaitUninterruptibly(latch, LIMIT_SECONDS, TimeUnit.SECONDS),
                "a step of the test was not reached");
    }

    /** Runs the call on a thread of its own, and returns its end once that thread waits for the file. */
    private static CompletableFuture<Void> startWaiting(Runnable call) {
        CompletableFuture<Void> end = new CompletableFuture<>();
        Thread thread = Thread.ofPlatform().daemon().start(() -> {
            try {
                call.run();
                end.complete(null);
            } catch (Throwable t) {
                end.completeExceptionally(t);
            }
        });

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            assertFalse(end.isDone(), "the call did not wait");
            assertTrue(System.nanoTime() < deadline, "the call does not get to the file");
            Thread.onSpinWait();
        }
        return end;
    }

    /** As Minecraft's own method: on this thread, past the gate. */
    private Void writeDirectly(int value) {
        try {
            LevelDataFile.write(new LevelDirectory(this.folder), root(value));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return null;
    }

    private void checkOnDisk(String name, int value) throws IOException {
        assertEquals(root(value), NbtIo.readCompressed(this.folder.resolve(name), NbtAccounter.unlimitedHeap()));
    }

    @Test
    void savesReturnWhileOneIsHeldAndOnlyTheNewestFollows() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> second = this.save(2);
        CompletableFuture<Void> third = this.save(3);
        assertFalse(first.isDone());
        assertTrue(this.begun.isEmpty(), "two writes run at the same time");

        held.pass();
        awaitSuccess(first);
        Attempt last = this.nextAttempt();
        assertFalse(second.isDone(), "a save has ended before its content was written");
        this.checkOnDisk("level.dat", 1);

        last.pass();
        awaitSuccess(second);
        awaitSuccess(third);
        this.checkOnDisk("level.dat", 3);
        this.checkOnDisk("level.dat_old", 1);
        assertTrue(this.file.flush());
        assertTrue(this.begun.isEmpty(), "replaced content was written");
    }

    /** Newer content has all that the failed one had, so its write decides. */
    @Test
    void aFailedSaveEndsWithTheNewerOne() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> second = this.save(2);

        held.fail();
        Attempt next = this.nextAttempt();
        assertFalse(first.isDone(), "the save has ended while newer content was being written");
        next.pass();
        awaitSuccess(first);
        awaitSuccess(second);
        this.checkOnDisk("level.dat", 2);
    }

    @Test
    void bothSavesFailIfTheNewerOneDoes() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> second = this.save(2);

        held.fail();
        this.nextAttempt().fail();
        awaitFailure(first);
        awaitFailure(second);
        assertFalse(Files.exists(this.folder.resolve("level.dat")));
    }

    @Test
    void aFlushTriesFailedContentAgain() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        this.nextAttempt().fail();
        awaitFailure(first);

        CompletableFuture<Boolean> failing = CompletableFuture.supplyAsync(this.file::flush, this.threads);
        this.nextAttempt().fail();
        assertFalse(failing.get(LIMIT_SECONDS, TimeUnit.SECONDS), "the flush did not report the failure");

        CompletableFuture<Boolean> flushed = CompletableFuture.supplyAsync(this.file::flush, this.threads);
        Attempt last = this.nextAttempt();
        assertFalse(flushed.isDone(), "the flush did not wait");
        last.pass();
        assertTrue(flushed.get(LIMIT_SECONDS, TimeUnit.SECONDS));
        this.checkOnDisk("level.dat", 1);
    }

    @Test
    void aLaterSaveReplacesFailedContent() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        this.nextAttempt().fail();
        awaitFailure(first);

        CompletableFuture<Void> second = this.save(2);
        this.nextAttempt().pass();
        awaitSuccess(second);
        assertTrue(this.file.flush());
        assertTrue(this.begun.isEmpty(), "the failed content was written after the newer one");
        this.checkOnDisk("level.dat", 2);
        assertFalse(Files.exists(this.folder.resolve("level.dat_old")));
    }

    @Test
    void closingWaitsForEverythingSaved() throws Exception {
        this.save(1);
        Attempt held = this.nextAttempt();
        this.save(2);
        CompletableFuture<Void> closing = CompletableFuture.runAsync(this.file::close, this.threads);

        held.pass();
        Attempt last = this.nextAttempt();
        assertFalse(closing.isDone(), "the file was closed during a write");
        last.pass();
        awaitSuccess(closing);
        this.checkOnDisk("level.dat", 2);

        assertTrue(this.file.isClosed());
        assertThrows(IllegalStateException.class, () -> this.save(3));
    }

    /** Nobody is left who could do it later. */
    @Test
    void closingTriesFailedContentAgain() throws Exception {
        this.save(1);
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> closing = CompletableFuture.runAsync(this.file::close, this.threads);

        held.fail();
        this.nextAttempt().pass();
        awaitSuccess(closing);
        this.checkOnDisk("level.dat", 1);
    }

    @Test
    void closingEndsIfTheDiskNeverTakesTheContent() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        this.nextAttempt().fail();
        awaitFailure(first);

        CompletableFuture<Void> closing = CompletableFuture.runAsync(this.file::close, this.threads);
        this.nextAttempt().fail();
        this.nextAttempt().fail();
        awaitSuccess(closing);
        assertTrue(this.begun.isEmpty());
    }

    /** A full disk is why a write may have failed, so the check also follows that one. */
    @Test
    void theWriterLooksForSpaceAndTheServerAsksForTheWarning() throws Exception {
        this.spaceLow.set(true);
        CompletableFuture<Void> first = this.save(1);
        Attempt held = this.nextAttempt();
        assertFalse(this.file.takeSpaceWarning());
        held.fail();
        awaitFailure(first);

        assertNotSame(Thread.currentThread(), this.spaceChecker.get());
        assertTrue(this.file.takeSpaceWarning());
        assertFalse(this.file.takeSpaceWarning(), "one check gave two warnings");

        this.spaceLow.set(false);
        CompletableFuture<Void> second = this.save(2);
        this.nextAttempt().pass();
        awaitSuccess(second);
        assertFalse(this.file.takeSpaceWarning());
    }

    @Test
    void aFailedSpaceCheckHoldsUpNothing() throws Exception {
        LevelFile unchecked = new LevelFile(new LevelDirectory(this.folder), () -> {
            throw new IllegalStateException("the test fails this check");
        }, this.threads);
        unchecked.setGate(this::hold);

        CompletableFuture<Void> first = unchecked.save(root(1));
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> second = unchecked.save(root(2));
        held.pass();
        awaitSuccess(first);
        this.nextAttempt().pass();
        awaitSuccess(second);

        assertTrue(unchecked.flush());
        assertFalse(unchecked.takeSpaceWarning());
        unchecked.close();
        this.checkOnDisk("level.dat", 2);
    }

    /** Otherwise the second caller would unlock the world during the write. */
    @Test
    void everyCloseWaitsForTheLastWrite() throws Exception {
        this.save(1);
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> first = startWaiting(this.file::close);
        CompletableFuture<Void> second = startWaiting(this.file::close);

        held.pass();
        awaitSuccess(first);
        awaitSuccess(second);
        this.checkOnDisk("level.dat", 1);
        this.file.close();
        assertTrue(this.begun.isEmpty(), "a later close wrote the file again");
    }

    @Test
    void aDirectSaveIsWrittenInTheBackground() throws Exception {
        AtomicBoolean direct = new AtomicBoolean();
        CompoundTag root = root(1);
        CompletableFuture<Void> saving = startWaiting(() -> this.file.saveDirectly(root, () -> {
            direct.set(true);
            return null;
        }));
        Attempt held = this.nextAttempt();
        root.putInt("later", 1);

        held.pass();
        awaitSuccess(saving);
        assertFalse(direct.get(), "Minecraft wrote the file as well");
        this.checkOnDisk("level.dat", 1);
    }

    /** Also after the closing file has tried its failed content again, which is older. */
    @Test
    void aDirectSaveDuringTheCloseComesAfterIt() throws Exception {
        this.save(1);
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> closing = startWaiting(this.file::close);
        AtomicBoolean direct = new AtomicBoolean();
        CompletableFuture<Void> saving = startWaiting(() -> this.file.saveDirectly(root(2), () -> {
            direct.set(true);
            return this.writeDirectly(2);
        }));

        held.fail();
        Attempt again = this.nextAttempt();
        assertFalse(direct.get(), "the direct save didn't wait for the close");
        again.pass();
        awaitSuccess(closing);
        awaitSuccess(saving);
        this.checkOnDisk("level.dat", 2);
        this.checkOnDisk("level.dat_old", 1);
    }

    /** The content was reported as lost. Minecraft's own writes are newer. */
    @Test
    void lostContentIsNotWrittenAfterTheClose() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        this.nextAttempt().fail();
        awaitFailure(first);
        CompletableFuture<Void> closing = CompletableFuture.runAsync(this.file::close, this.threads);
        this.nextAttempt().fail();
        this.nextAttempt().fail();
        awaitSuccess(closing);

        this.file.saveDirectly(root(2), () -> this.writeDirectly(2));
        assertTrue(this.begun.isEmpty(), "the lost content was tried again");
        this.checkOnDisk("level.dat", 2);
        assertFalse(Files.exists(this.folder.resolve("level.dat_old")));
        assertTrue(this.file.runIfWritten(() -> true), "the lost content still counts as newer than the file");
    }

    @Test
    void anAccessComesBetweenEarlierAndLaterSaves() throws Exception {
        this.save(1);
        Attempt held = this.nextAttempt();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        CompletableFuture<Void> access = startWaiting(() -> this.file.runInOrder(() -> {
            entered.countDown();
            awaitLatch(released);
            return this.writeDirectly(2);
        }));
        CompletableFuture<Void> third = this.save(3);
        CompletableFuture<Void> fourth = this.save(4);
        assertEquals(1, entered.getCount(), "the access began during a write");

        held.pass();
        awaitLatch(entered);
        this.checkOnDisk("level.dat", 1);
        assertTrue(this.begun.isEmpty(), "a write began during the access");

        released.countDown();
        awaitSuccess(access);
        this.nextAttempt().pass();
        awaitSuccess(third);
        awaitSuccess(fourth);
        this.checkOnDisk("level.dat", 4);
        this.checkOnDisk("level.dat_old", 2);
    }

    /** The later save has content, but it isn't in the file when the change would read it. */
    @Test
    void aChangeDoesNotRunAfterAFailedWriteWithANewerSaveBehindIt() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        this.nextAttempt().pass();
        awaitSuccess(first);

        CompletableFuture<Void> second = this.save(2);
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> refused = startWaiting(() -> assertFalse(
                this.file.runIfWritten(() -> fail("the change ran on the older file"))));
        CompletableFuture<Void> third = this.save(3);

        held.fail();
        awaitSuccess(refused);
        Attempt last = this.nextAttempt();
        this.checkOnDisk("level.dat", 1);
        last.pass();
        awaitSuccess(second);
        awaitSuccess(third);
        this.checkOnDisk("level.dat", 3);

        assertTrue(this.file.runIfWritten(() -> {
            this.writeDirectly(4);
            return true;
        }), "the file did not recover");
        this.checkOnDisk("level.dat", 4);
        this.checkOnDisk("level.dat_old", 3);
    }

    /** The write after the change isn't what the change builds on. */
    @Test
    void aChangeDoesNotWaitForALaterSave() throws Exception {
        this.save(1);
        Attempt held = this.nextAttempt();
        CompletableFuture<Void> change = startWaiting(() -> assertTrue(this.file.runIfWritten(() -> {
            this.writeDirectly(2);
            return true;
        })));
        CompletableFuture<Void> third = this.save(3);

        held.pass();
        Attempt later = this.nextAttempt();
        awaitSuccess(change);
        this.checkOnDisk("level.dat", 2);
        later.fail();
        awaitFailure(third);
    }

    @Test
    void failedContentOutlivesARefusedChangeAndIsWrittenBeforeTheNext() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        this.nextAttempt().fail();
        awaitFailure(first);

        CompletableFuture<Void> refused = startWaiting(() -> assertFalse(
                this.file.runIfWritten(() -> fail("the change ran without the failed content"))));
        this.nextAttempt().fail();
        awaitSuccess(refused);

        CompletableFuture<Void> change = startWaiting(() -> assertTrue(this.file.runIfWritten(() -> {
            this.writeDirectly(2);
            return true;
        })));
        this.nextAttempt().pass();
        awaitSuccess(change);
        this.checkOnDisk("level.dat", 2);
        this.checkOnDisk("level.dat_old", 1);
        assertTrue(this.file.flush());
        assertTrue(this.begun.isEmpty(), "the failed content was written over the change");
    }

    /** So Minecraft's own write can check the lock when it has the file, and not before. */
    @Test
    void aDirectSaveBehindTheUnlockFindsTheWorldUnlocked() throws Exception {
        this.file.close();
        AtomicBoolean locked = new AtomicBoolean(true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        CompletableFuture<Void> unlocking = CompletableFuture.runAsync(() -> this.file.runInOrder(() -> {
            entered.countDown();
            awaitLatch(released);
            locked.set(false);
            return null;
        }), this.threads);
        awaitLatch(entered);

        IllegalStateException unlocked = new IllegalStateException("the world is unlocked");
        CompletableFuture<Void> saving = startWaiting(() -> this.file.saveDirectly(root(1), () -> {
            if (!locked.get()) {
                throw unlocked;
            }
            return this.writeDirectly(1);
        }));
        released.countDown();
        awaitSuccess(unlocking);

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> saving.get(LIMIT_SECONDS, TimeUnit.SECONDS));
        assertSame(unlocked, failure.getCause());
        assertFalse(Files.exists(this.folder.resolve("level.dat")));
    }

    /** As Minecraft does it when it changes the file: the save is a part of the access. */
    @Test
    void aSaveInAnAccessWritesDirectly() throws IOException {
        this.file.runInOrder(() -> {
            this.file.saveDirectly(root(1), () -> this.writeDirectly(1));
            return null;
        });
        assertTrue(this.begun.isEmpty(), "the save has left the access");
        this.checkOnDisk("level.dat", 1);
    }

    @Test
    void aFailedAccessGivesTheFileBack() throws Exception {
        IllegalStateException failure = new IllegalStateException("the test fails this access");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> this.file.runInOrder(() -> {
            throw failure;
        })));

        CompletableFuture<Void> saved = this.save(1);
        this.nextAttempt().pass();
        awaitSuccess(saved);
        this.checkOnDisk("level.dat", 1);
    }

    /** What is attached to a save may wait for another thread that saves. */
    @Test
    void theFileTakesSavesWhileASaveReportsItsEnd() throws Exception {
        CompletableFuture<Void> first = this.save(1);
        Attempt held = this.nextAttempt();
        CompletableFuture<CompletableFuture<Void>> second = first.thenApply(
                _ -> CompletableFuture.supplyAsync(() -> this.save(2), this.threads)
                        .orTimeout(LIMIT_SECONDS, TimeUnit.SECONDS).join());

        held.pass();
        CompletableFuture<Void> saved = second.get(LIMIT_SECONDS, TimeUnit.SECONDS);
        this.nextAttempt().pass();
        awaitSuccess(saved);
        this.checkOnDisk("level.dat", 2);
    }

    /** Otherwise the stopping server would wait for a write that nobody runs. */
    @Test
    void contentStaysIfNoThreadTakesIt() throws Exception {
        RejectedExecutionException refusal = new RejectedExecutionException("the test refuses this task");
        AtomicBoolean refusing = new AtomicBoolean(true);
        LevelFile refused = new LevelFile(new LevelDirectory(this.folder), () -> false, task -> {
            if (refusing.get()) {
                throw refusal;
            }
            this.threads.execute(task);
        });

        CompletableFuture<Void> first = refused.save(root(1));
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> first.get(LIMIT_SECONDS, TimeUnit.SECONDS));
        assertSame(refusal, failure.getCause());
        assertFalse(refused.flush(), "the flush did not report the refusal");

        refusing.set(false);
        assertTrue(refused.flush());
        this.checkOnDisk("level.dat", 1);
    }

    /** The later save relies on the one before it, whose thread is just being refused. */
    @Test
    void aSaveDuringARefusalIsStillWritten() throws Exception {
        CountDownLatch handingOver = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        AtomicBoolean refusing = new AtomicBoolean(true);
        LevelFile refused = new LevelFile(new LevelDirectory(this.folder), () -> false, task -> {
            if (refusing.getAndSet(false)) {
                handingOver.countDown();
                awaitLatch(released);
                throw new RejectedExecutionException("the test refuses this task");
            }
            this.threads.execute(task);
        });

        CompletableFuture<CompletableFuture<Void>> first = CompletableFuture.supplyAsync(
                () -> refused.save(root(1)), this.threads);
        awaitLatch(handingOver);
        CompletableFuture<Void> second = refused.save(root(2));
        assertFalse(second.isDone());

        released.countDown();
        awaitSuccess(first.get(LIMIT_SECONDS, TimeUnit.SECONDS));
        awaitSuccess(second);
        this.checkOnDisk("level.dat", 2);
        assertFalse(Files.exists(this.folder.resolve("level.dat_old")), "the refused content was written");
    }
}
