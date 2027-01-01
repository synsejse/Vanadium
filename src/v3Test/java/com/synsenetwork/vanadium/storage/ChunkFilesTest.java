package com.synsenetwork.vanadium.storage;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.storage.TestDisk.Gate;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** On Minecraft's own region files. That its storages use the queues is for the live suite. */
@Timeout(60)
final class ChunkFilesTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final int SLOTS = 2;

    /** So that the next file to be opened makes another one retire. */
    private static final int FEW_FILES = 2;

    /** Three in one region, and others in regions on all sides of the origin. */
    private static final ChunkPos HELD = new ChunkPos(3, 4);
    private static final ChunkPos SAME_FILE = new ChunkPos(31, 0);
    private static final ChunkPos ALSO_SAME_FILE = new ChunkPos(5, 6);
    private static final List<ChunkPos> OTHER_FILES =
            List.of(new ChunkPos(32, 0), new ChunkPos(-1, 0), new ChunkPos(0, -1), new ChunkPos(-33, -32));

    /** Its write occupies the only slot while a test queues requests for other files. */
    private static final ChunkPos IN_THE_SLOT = inOtherFile(0);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @TempDir
    private Path folder;

    private final ExecutorService threads = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());

    /** What would try failed writes again, for the test to run once the delay is over. */
    private final Queue<Runnable> retries = new ConcurrentLinkedQueue<>();
    private TestDisk disk;
    private ChunkFiles files;

    @BeforeEach
    void open() {
        this.disk = new TestDisk(this.folder);
        this.files = this.files(SLOTS, Runnable::run);
    }

    @AfterEach
    void close() throws IOException {
        this.files.close();
        this.threads.shutdownNow();
        assertEquals(0, this.disk.doubleOpenings(), "a file was open twice at a time");
    }

    /** @param encoders run at once in most tests, so that the order in which a file gets to its work is known */
    private ChunkFiles files(int slots, Executor encoders) {
        return this.files(slots, encoders, ChunkFiles.MAX_OPEN_FILES);
    }

    private ChunkFiles files(int slots, Executor encoders, int maxOpenFiles) {
        return new ChunkFiles("test", this.disk, new DiskSlots(slots, this.threads), encoders,
                this.retries::add, maxOpenFiles);
    }

    private void keepFewFiles(int maxOpenFiles) throws IOException {
        this.files.close();
        this.files = this.files(SLOTS, Runnable::run, maxOpenFiles);
    }

    /** In a file that none of the constants is in, and another one for each index. */
    private static ChunkPos inOtherFile(int index) {
        return new ChunkPos(index * ChunkPos.REGION_SIZE, 2 * ChunkPos.REGION_SIZE);
    }

    /** One after the other, which closes the files that were used before once nothing else is asked of them. */
    private void useOtherFiles(int firstIndex, int count) {
        for (int i = firstIndex; i < firstIndex + count; i++) {
            get(this.store(inOtherFile(i), i));
        }
    }

    private void awaitRegions(int count) {
        Threads.await(() -> this.files.regionCount() == count,
                () -> this.files.regionCount() + " regions are kept instead of " + count);
    }

    private static CompoundTag chunk(int value) {
        CompoundTag chunk = new CompoundTag();
        chunk.putInt("value", value);
        return chunk;
    }

    private CompletableFuture<Void> store(ChunkPos pos, int value) {
        CompoundTag chunk = chunk(value);
        return this.files.store(pos, () -> chunk);
    }

    /** Encoders get threads of their own, so that a test can hold some of them. */
    private void encodeOnThreads(int maxOpenFiles) throws IOException {
        this.files.close();
        this.files = this.files(SLOTS, this.threads, maxOpenFiles);
    }

    /** Its encoder ends once the gate is released. */
    private CompletableFuture<Void> storeBehind(Gate gate, ChunkPos pos, Supplier<CompoundTag> data) {
        CompletableFuture<Void> stored = this.files.store(pos, () -> {
            gate.pass();
            return data.get();
        });
        Threads.await(gate.entered, "the encoder did not begin");
        return stored;
    }

    private CompletableFuture<Void> closeOnThread() {
        CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> {
            try {
                this.files.close();
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, this.threads);
        Threads.await(this.files::isClosed, "the close did not begin");
        return closing;
    }

    private static <T> T get(CompletableFuture<T> future) {
        Threads.await(future::isDone, "the storage did not answer");
        return future.join();
    }

    private static Throwable failure(CompletableFuture<?> future) {
        Threads.await(future::isDone, "the storage did not answer");
        return assertThrows(CompletionException.class, future::join).getCause();
    }

    private void assertReads(ChunkPos pos, int value) {
        assertEquals(Optional.of(chunk(value)), get(this.files.read(pos)), () -> "chunk " + pos);
    }

    /** With nothing of Vanadium's, and while nobody else has the files open. */
    private @Nullable CompoundTag readWithMinecraft(ChunkPos pos) throws IOException {
        try (RegionFileStorage storage = new RegionFileStorage(TestDisk.INFO, this.folder, false)) {
            return storage.read(pos);
        }
    }

    private int countOperations(String operation) {
        return (int) this.disk.operations().stream().filter(operation::equals).count();
    }

    @Test
    void aHeldWriteOnlyHoldsItsOwnFile() {
        get(this.store(SAME_FILE, 1));
        try (Gate gate = this.disk.holdWrite(HELD)) {
            CompletableFuture<Void> held = this.store(HELD, 2);
            Threads.await(gate.entered, "the write did not begin");
            CompletableFuture<Optional<CompoundTag>> sameFile = this.files.read(SAME_FILE);

            for (int i = 0; i < OTHER_FILES.size(); i++) {
                ChunkPos pos = OTHER_FILES.get(i);
                get(this.store(pos, i));
                this.assertReads(pos, i);
            }
            assertFalse(held.isDone());
            assertFalse(sameFile.isDone(), "a file was used twice at a time");

            gate.release();
            get(held);
            assertEquals(Optional.of(chunk(1)), get(sameFile));
        }
    }

    /** The data is in no file yet, and then only the newest gets there. */
    @Test
    void readersSeeWhatWasStoredBefore() {
        try (Gate gate = this.disk.holdWrite(HELD)) {
            CompletableFuture<Void> held = this.store(HELD, 0);
            Threads.await(gate.entered, "the write did not begin");
            CompletableFuture<Void> first = this.store(SAME_FILE, 1);
            CompletableFuture<Optional<CompoundTag>> afterFirst = this.files.read(SAME_FILE);
            CompletableFuture<Void> deleted = this.files.store(SAME_FILE, IOWorker.STORE_EMPTY);
            CompletableFuture<Optional<CompoundTag>> afterDeletion = this.files.read(SAME_FILE);
            CollectFields deletedFields = new CollectFields(new FieldSelector(IntTag.TYPE, "value"));
            CompletableFuture<Void> deletedScan = this.files.scan(SAME_FILE, deletedFields);
            CompoundTag newest = chunk(3);
            CompletableFuture<Void> last = this.files.store(SAME_FILE, () -> newest);
            CompletableFuture<Optional<CompoundTag>> afterLast = this.files.read(SAME_FILE);
            CollectFields fields = new CollectFields(new FieldSelector(IntTag.TYPE, "value"));
            CompletableFuture<Void> scan = this.files.scan(SAME_FILE, fields);

            gate.release();
            assertEquals(Optional.of(chunk(1)), get(afterFirst));
            assertEquals(Optional.empty(), get(afterDeletion));
            get(deletedScan);
            assertNull(deletedFields.getResult());
            CompoundTag read = get(afterLast).orElseThrow();
            assertEquals(newest, read);
            assertNotSame(newest, read, "the reader may change what it gets");
            get(scan);
            assertEquals(newest, fields.getResult());

            get(held);
            get(first);
            get(deleted);
            get(last);
        }
        assertEquals(1, this.countOperations("write " + SAME_FILE.x() + " " + SAME_FILE.z()));
        this.assertReads(SAME_FILE, 3);
    }

    /** Each thread has chunks of its own, and all of them share the files. */
    @Test
    void threadsReadTheirOwnWrites() {
        Threads.runTogether(4, LIMIT, index -> {
            for (int i = 0; i < 200; i++) {
                ChunkPos pos = new ChunkPos(i % 5 * ChunkPos.REGION_SIZE + index, -1);
                this.store(pos, i);
                this.assertReads(pos, i);
            }
            get(this.files.synchronize(true));
        });
        assertTrue(this.disk.mostRunning() <= SLOTS, this.disk.mostRunning() + " operations ran at a time");
    }

    @Test
    void aFloodOnManyFilesStaysWithinTheSlots() {
        List<CompletableFuture<Void>> writes = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            writes.add(this.store(new ChunkPos(i % 40 * ChunkPos.REGION_SIZE, i / 40), i));
        }
        writes.forEach(ChunkFilesTest::get);
        assertTrue(this.disk.mostRunning() <= SLOTS, this.disk.mostRunning() + " operations ran at a time");
    }

    /** @param clock in nanoseconds, so that a slow machine ends no slice early */
    private void useOneSlot(Executor encoders, LongSupplier clock) throws IOException {
        this.files.close();
        this.files = new ChunkFiles("test", this.disk, new DiskSlots(1, this.threads, clock), encoders,
                this.retries::add, ChunkFiles.MAX_OPEN_FILES);
    }

    /** Until the gate is released, requests for all other files only queue, in the order in which they are made. */
    private void occupySlot(Gate gate) {
        this.store(IN_THE_SLOT, 0);
        Threads.await(gate.entered, "the write did not begin");
    }

    /** In the file of {@link #HELD}, by index within the region. */
    private static ChunkPos inSameFile(int index) {
        return new ChunkPos(index % ChunkPos.REGION_SIZE, index / ChunkPos.REGION_SIZE);
    }

    @Test
    void aBurstOfStoresDoesNotWaitForARoundOfWritesEach() throws IOException {
        this.assertBurstPassesOtherWriters(index -> this.store(inSameFile(index), index));
    }

    @Test
    void aBurstOfReadsDoesNotWaitForARoundOfWritesEach() throws IOException {
        this.assertBurstPassesOtherWriters(index -> this.files.read(inSameFile(index)));
    }

    /**
     * Counts the writes to other files that begin before the read behind the burst is answered. With one slot and a
     * clock that stands still, that is the same number on each machine.
     *
     * @param request stores the chunk with the index, or reads it while there is none
     */
    private void assertBurstPassesOtherWriters(IntConsumer request) throws IOException {
        int burst = 462;
        int writingFiles = 8;
        int writesPerFile = 32;
        int mostRounds = 8;
        this.useOneSlot(Runnable::run, () -> 0);

        List<CompletableFuture<Void>> otherWrites = new ArrayList<>();
        try (Gate gate = this.disk.holdWrite(IN_THE_SLOT)) {
            this.occupySlot(gate);
            for (int file = 1; file <= writingFiles; file++) {
                ChunkPos first = inOtherFile(file);
                for (int i = 0; i < writesPerFile; i++) {
                    otherWrites.add(this.store(new ChunkPos(first.x() + i, first.z()), i));
                }
            }
            for (int i = 0; i < burst; i++) {
                request.accept(i);
            }
            ChunkPos last = inSameFile(burst);
            CompletableFuture<Integer> writesBefore =
                    this.files.read(last).thenApply(_ -> this.disk.writesToOtherFiles(last));

            gate.release();
            int count = get(writesBefore);
            assertTrue(count <= mostRounds * writingFiles, count + " writes to other files came before the read");
            assertTrue(count > writingFiles, "the other files had to wait for the whole burst");
        }
        otherWrites.forEach(ChunkFilesTest::get);
    }

    /** The cheap request before it shares its slice, and what comes after it lets the other file go first. */
    @Test
    void aSlowRequestEndsItsSlice() throws IOException {
        AtomicLong nanos = new AtomicLong();
        this.useOneSlot(Runnable::run, nanos::get);
        Queue<String> answers = new ConcurrentLinkedQueue<>();
        try (Gate gate = this.disk.holdWrite(IN_THE_SLOT)) {
            this.occupySlot(gate);
            this.files.read(HELD).thenRun(() -> answers.add("cheap"));
            this.files.read(HELD).thenRun(() -> {
                answers.add("slow");
                nanos.addAndGet(Duration.ofSeconds(1).toNanos());
            });
            CompletableFuture<Void> last = this.files.read(HELD).thenRun(() -> answers.add("last"));
            this.files.read(OTHER_FILES.getFirst()).thenRun(() -> answers.add("other file"));

            gate.release();
            get(last);
        }
        assertEquals(List.of("cheap", "slow", "other file", "last"), List.copyOf(answers));
    }

    /** Neither the chunk that waits in the busy file nor the other file has to wait until the requests end. */
    @Test
    void aBusyFileAndOthersAreStillWritten() throws IOException {
        int reads = 4096;
        this.useOneSlot(Runnable::run, () -> 0);
        AtomicInteger answered = new AtomicInteger();
        try (Gate gate = this.disk.holdWrite(IN_THE_SLOT)) {
            this.occupySlot(gate);
            CompletableFuture<Integer> readsBeforeWrite = this.store(HELD, 1).thenApply(_ -> answered.get());
            for (int i = 0; i < reads; i++) {
                this.files.read(SAME_FILE).thenRun(answered::incrementAndGet);
            }
            CompletableFuture<Integer> readsBeforeOther =
                    this.store(OTHER_FILES.getFirst(), 2).thenApply(_ -> answered.get());

            gate.release();
            int beforeWrite = get(readsBeforeWrite);
            int beforeOther = get(readsBeforeOther);
            assertTrue(beforeWrite < reads, "the busy file was not written before its last request");
            assertTrue(beforeOther < beforeWrite, "the other file waited for the busy one");
        }
    }

    /** Only requests share a slot. */
    @Test
    void filesTakeTurnsWithEachWrite() throws IOException {
        this.useOneSlot(Runnable::run, () -> 0);
        try (Gate gate = this.disk.holdWrite(IN_THE_SLOT)) {
            this.occupySlot(gate);
            for (int x = 0; x < 3; x++) {
                this.store(new ChunkPos(x, 0), x);
            }
            for (int x = 32; x < 35; x++) {
                this.store(new ChunkPos(x, 0), x);
            }
            CompletableFuture<Void> saved = this.files.synchronize(false);

            gate.release();
            get(saved);
        }
        assertEquals(List.of("write 0 64", "write 0 0", "write 32 0", "write 1 0", "write 33 0", "write 2 0",
                "write 34 0"), this.disk.operations());
    }

    /** More requests than fit in a slice come after those of the held chunk, and only these wait. */
    @Test
    void aHeldChunkKeepsItsOrderAcrossSlices() throws IOException {
        this.useOneSlot(this.threads, () -> 0);
        try (Gate slot = this.disk.holdWrite(IN_THE_SLOT); Gate encoder = new Gate()) {
            this.occupySlot(slot);
            this.store(HELD, 1);
            CompletableFuture<Optional<CompoundTag>> afterFirst = this.files.read(HELD);
            CompletableFuture<Void> held = this.storeBehind(encoder, HELD, () -> chunk(2));
            CompletableFuture<Optional<CompoundTag>> afterHeld = this.files.read(HELD);
            CompletableFuture<Void> newest = this.store(HELD, 3);
            List<CompletableFuture<Optional<CompoundTag>>> others = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                others.add(this.files.read(SAME_FILE));
            }
            CompletableFuture<Optional<CompoundTag>> afterNewest = this.files.read(HELD);

            slot.release();
            assertEquals(Optional.of(chunk(1)), get(afterFirst));
            others.forEach(ChunkFilesTest::get);
            assertFalse(held.isDone() || afterHeld.isDone() || newest.isDone() || afterNewest.isDone(),
                    "a request passed the store before it");

            encoder.release();
            assertEquals(Optional.of(chunk(2)), get(afterHeld));
            assertEquals(Optional.of(chunk(3)), get(afterNewest));
            get(held);
            get(newest);
        }
        this.assertReads(HELD, 3);
    }

    /** The encoder is none of the disk's business: with a single slot, another file is still written. */
    @Test
    void aSlowEncoderHoldsNoSlot() throws IOException {
        this.files.close();
        this.files = this.files(1, this.threads);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            CompletableFuture<Void> slow = this.files.store(HELD, () -> {
                Threads.await(gate, "the encoder was not released");
                return chunk(1);
            });
            CompletableFuture<Optional<CompoundTag>> read = this.files.read(HELD);

            get(this.store(OTHER_FILES.getFirst(), 2));
            this.assertReads(OTHER_FILES.getFirst(), 2);
            assertFalse(slow.isDone());
            assertFalse(read.isDone(), "a reader passed the store before it");

            gate.countDown();
            get(slow);
            assertEquals(Optional.of(chunk(1)), get(read));
        } finally {
            gate.countDown();
        }
    }

    /** Whatever is asked of the others in the same file, also of one that isn't there yet. */
    @Test
    void aHeldEncoderOnlyHoldsItsOwnChunk() throws IOException {
        this.encodeOnThreads(ChunkFiles.MAX_OPEN_FILES);
        get(this.store(HELD, 0));
        get(this.store(SAME_FILE, 1));
        try (Gate gate = new Gate()) {
            CompletableFuture<Void> held = this.storeBehind(gate, HELD, () -> chunk(2));
            CompletableFuture<Optional<CompoundTag>> read = this.files.read(HELD);
            CollectFields heldFields = new CollectFields(new FieldSelector(IntTag.TYPE, "value"));
            CompletableFuture<Void> scan = this.files.scan(HELD, heldFields);

            this.assertReads(SAME_FILE, 1);
            CollectFields fields = new CollectFields(new FieldSelector(IntTag.TYPE, "value"));
            get(this.files.scan(SAME_FILE, fields));
            assertEquals(chunk(1), fields.getResult());
            get(this.store(SAME_FILE, 3));
            this.assertReads(SAME_FILE, 3);
            assertEquals(2, this.countWrites(SAME_FILE));
            get(this.store(ALSO_SAME_FILE, 4));
            get(this.files.store(ALSO_SAME_FILE, IOWorker.STORE_EMPTY));
            assertEquals(Optional.empty(), get(this.files.read(ALSO_SAME_FILE)));
            assertFalse(held.isDone() || read.isDone() || scan.isDone(), "a request passed the store before it");

            gate.release();
            get(held);
            assertEquals(Optional.of(chunk(2)), get(read));
            get(scan);
            assertEquals(chunk(2), heldFields.getResult());
        }
    }

    /** Later stores are encoded already, and still wait for the first one. */
    @Test
    void requestsBehindAHeldEncoderKeepTheirOrder() throws IOException {
        this.encodeOnThreads(ChunkFiles.MAX_OPEN_FILES);
        try (Gate first = new Gate(); Gate last = new Gate()) {
            CompletableFuture<Void> held = this.storeBehind(first, HELD, () -> chunk(1));
            CompletableFuture<Optional<CompoundTag>> afterFirst = this.files.read(HELD);
            CompletableFuture<Void> deleted = this.files.store(HELD, IOWorker.STORE_EMPTY);
            CompletableFuture<Optional<CompoundTag>> afterDeletion = this.files.read(HELD);
            CompletableFuture<Void> newest = this.storeBehind(last, HELD, () -> chunk(3));
            CompletableFuture<Optional<CompoundTag>> afterNewest = this.files.read(HELD);

            this.assertOthersAreServed();
            assertFalse(held.isDone() || afterFirst.isDone() || deleted.isDone() || afterDeletion.isDone());

            first.release();
            assertEquals(Optional.of(chunk(1)), get(afterFirst));
            assertEquals(Optional.empty(), get(afterDeletion));
            get(held);
            get(deleted);
            this.assertOthersAreServed();
            assertFalse(newest.isDone() || afterNewest.isDone(), "the second encoder was not waited for");

            last.release();
            assertEquals(Optional.of(chunk(3)), get(afterNewest));
            get(newest);
        }
        this.assertReads(HELD, 3);
    }

    /** In the file of the held chunks. */
    private void assertOthersAreServed() {
        get(this.store(ALSO_SAME_FILE, 7));
        this.assertReads(ALSO_SAME_FILE, 7);
    }

    /** A save waits for the encoders before it, in whichever order they end, and for none that comes later. */
    @Test
    void aSaveWaitsForTheEncodersBeforeIt() throws IOException {
        this.encodeOnThreads(ChunkFiles.MAX_OPEN_FILES);
        try (Gate first = new Gate(); Gate second = new Gate(); Gate later = new Gate()) {
            CompletableFuture<Void> firstStored = this.storeBehind(first, HELD, () -> chunk(1));
            CompletableFuture<Void> secondStored = this.storeBehind(second, SAME_FILE, () -> chunk(2));
            CompletableFuture<Void> saved = this.files.synchronize(true);
            CompletableFuture<Void> laterStored = this.storeBehind(later, ALSO_SAME_FILE, () -> chunk(3));

            second.release();
            get(secondStored);
            assertFalse(firstStored.isDone() || saved.isDone(), "the save did not wait for the other encoder");

            first.release();
            get(saved);
            assertTrue(firstStored.isDone(), "the save did not wait for the write");
            assertFalse(laterStored.isDone());
            assertEquals(List.of("write 31 0", "write 3 4", "flush"), this.disk.operations());

            later.release();
            get(laterStored);
        }
    }

    /** Each of the saves lacks the chunk, and the one after them lacks nothing. */
    @Test
    void allSavesThatWaitForAnEncoderHearOfItsFailure() throws IOException {
        this.encodeOnThreads(ChunkFiles.MAX_OPEN_FILES);
        get(this.store(HELD, 1));
        IllegalStateException thrown = new IllegalStateException("a broken chunk");
        try (Gate gate = new Gate()) {
            CompletableFuture<Void> held = this.storeBehind(gate, HELD, () -> {
                throw thrown;
            });
            CompletableFuture<Void> firstSave = this.files.synchronize(true);
            CompletableFuture<Void> secondSave = this.files.synchronize(true);
            CompletableFuture<Optional<CompoundTag>> read = this.files.read(HELD);
            this.assertOthersAreServed();
            assertFalse(held.isDone() || firstSave.isDone() || secondSave.isDone() || read.isDone());

            gate.release();
            assertEquals(thrown, failure(held));
            assertEquals(thrown, failure(firstSave));
            assertEquals(thrown, failure(secondSave));
            assertEquals(Optional.of(chunk(1)), get(read));
        }
        get(this.files.synchronize(true));
    }

    /** The older data may still get to the file meanwhile, and never after the newer. */
    @Test
    void aFailedWriteIsTriedAgainWhileNewerDataIsEncoded() throws IOException {
        this.encodeOnThreads(ChunkFiles.MAX_OPEN_FILES);
        this.disk.failWrites(HELD, 1);
        failure(this.store(HELD, 1));
        try (Gate gate = new Gate()) {
            CompletableFuture<Void> newer = this.storeBehind(gate, HELD, () -> chunk(2));
            this.runRetries();
            Threads.await(() -> this.countWrites(HELD) == 2, "the failed write waited for the encoder");
            assertFalse(newer.isDone());

            gate.release();
            get(newer);
        }
        this.assertReads(HELD, 2);
        this.files.close();
        assertEquals(chunk(2), this.readWithMinecraft(HELD));
    }

    @Test
    void aFailedEncoderKeepsWhatWasStoredBefore() {
        get(this.store(HELD, 1));
        IllegalStateException thrown = new IllegalStateException("a broken chunk");
        Supplier<CompoundTag> broken = () -> {
            throw thrown;
        };
        assertEquals(thrown, failure(this.files.store(HELD, broken)));
        this.assertReads(HELD, 1);
        assertEquals(thrown, failure(this.files.synchronize(true)));
        get(this.files.synchronize(true));
    }

    @Test
    void closingReportsAFailedEncoderEvenWithoutAnOpenFile() {
        IllegalStateException thrown = new IllegalStateException("a broken chunk");
        assertEquals(thrown, failure(this.files.store(HELD, () -> {
            throw thrown;
        })));
        IOException failure = assertThrows(IOException.class, this.files::close);
        assertEquals(thrown, failure.getSuppressed()[0]);
        assertEquals(0, this.disk.openRegions());
    }

    /** Who stored it hears of the failure, readers still see it, and a later save makes up for it. */
    @Test
    void aFailedWriteIsKeptAndTriedAgain() throws IOException {
        get(this.store(HELD, 1));
        get(this.store(SAME_FILE, 1));
        this.disk.failWrites(HELD, 2);

        assertInstanceOf(IOException.class, failure(this.store(HELD, 2)));
        this.assertReads(HELD, 2);
        this.assertReads(SAME_FILE, 1);

        assertThrows(CompletionException.class, () -> get(this.files.synchronize(true)),
                "a save that lacks a chunk is no success");
        this.assertReads(HELD, 2);

        get(this.files.synchronize(true));
        this.files.close();
        assertEquals(chunk(2), this.readWithMinecraft(HELD));
        assertEquals(chunk(1), this.readWithMinecraft(SAME_FILE));
    }

    @Test
    void anotherWriteToTheFileBringsAFailedOneAlong() {
        this.disk.failWrites(HELD, 1);
        failure(this.store(HELD, 1));
        get(this.store(SAME_FILE, 2));
        Threads.await(() -> this.countOperations("write " + HELD.x() + " " + HELD.z()) == 2,
                "the failed write was not tried again");
        this.assertReads(HELD, 1);
    }

    @Test
    void aFailedDeletionIsTriedAgainAndNewerDataReplacesIt() throws IOException {
        get(this.store(HELD, 1));
        get(this.store(SAME_FILE, 1));
        this.disk.failWrites(HELD, 1);
        this.disk.failWrites(SAME_FILE, 1);
        failure(this.files.store(HELD, IOWorker.STORE_EMPTY));
        failure(this.files.store(SAME_FILE, IOWorker.STORE_EMPTY));
        assertEquals(Optional.empty(), get(this.files.read(HELD)));

        get(this.store(SAME_FILE, 2));
        get(this.files.synchronize(true));
        this.files.close();
        assertNull(this.readWithMinecraft(HELD));
        assertEquals(chunk(2), this.readWithMinecraft(SAME_FILE));
    }

    private int countWrites(ChunkPos pos) {
        return this.countOperations("write " + pos.x() + " " + pos.z());
    }

    /** As when the delay of all regions with failed writes is over. Those that fail again wait for the next one. */
    private void runRetries() {
        for (int left = this.retries.size(); left > 0; left--) {
            this.retries.remove().run();
        }
    }

    /** Spread over the four regions around the origin, and none of the constants. For fewer than 576 chunks. */
    private static ChunkPos failing(int index) {
        return new ChunkPos(index % 64 - 32, index / 64 * 7 - 30);
    }

    private void storeFailing(int index, int value) {
        this.disk.failWrites(failing(index), Integer.MAX_VALUE);
        assertInstanceOf(IOException.class, failure(this.store(failing(index), value)));
    }

    @Test
    void aFailedWriteIsTriedAgainAfterTheDelay() throws IOException {
        this.disk.failWrites(HELD, 2);
        failure(this.store(HELD, 1));
        for (int i = 0; i < OTHER_FILES.size(); i++) {
            get(this.store(OTHER_FILES.get(i), i));
        }
        assertEquals(1, this.countWrites(HELD), "another file's write brought the failed one along");

        this.runRetries();
        Threads.await(() -> this.retries.size() == 1, "the second failure waits for nothing");
        assertEquals(2, this.countWrites(HELD));
        this.assertReads(HELD, 1);

        this.runRetries();
        Threads.await(() -> this.countWrites(HELD) == 3, "the failed write was not tried again");
        get(this.files.synchronize(true));
        assertEquals(3, this.countWrites(HELD), "the chunk was still taken for unwritten");
        assertTrue(this.retries.isEmpty());
        this.files.close();
        assertEquals(chunk(1), this.readWithMinecraft(HELD));
    }

    /** Else each write would be followed by all that fail. */
    @Test
    void writesThatSucceedBringAFailedOneAlongOncePerDelay() throws IOException {
        this.disk.failWrites(HELD, Integer.MAX_VALUE);
        failure(this.store(HELD, 1));
        for (int i = 0; i < 20; i++) {
            get(this.store(SAME_FILE, i));
        }
        assertEquals(2, this.countWrites(HELD));
        assertEquals(1, this.retries.size(), "a region asked for more than one retry at a time");

        this.runRetries();
        Threads.await(() -> this.retries.size() == 1, "the chunk was not tried after the delay");
        assertEquals(3, this.countWrites(HELD));
        assertThrows(IOException.class, this.files::close);
    }

    /** Both while it waits and while it is tried again. */
    @Test
    void newerDataReplacesAFailedWrite() throws IOException {
        this.disk.failWrites(HELD, 2);
        failure(this.store(HELD, 1));
        failure(this.store(HELD, 2));
        this.assertReads(HELD, 2);

        try (Gate gate = this.disk.holdWrite(HELD)) {
            this.runRetries();
            Threads.await(gate.entered, "the failed write was not tried again");
            CompletableFuture<Void> newest = this.store(HELD, 3);
            gate.release();
            get(newest);
        }
        this.assertReads(HELD, 3);
        get(this.files.synchronize(true));
        this.files.close();
        assertEquals(chunk(3), this.readWithMinecraft(HELD));
    }

    /** In several regions, whose chunks count together, and each only once. */
    @Test
    void tooManyFailedWritesAreToldOnceAndNoneIsDropped() throws IOException {
        AtomicInteger told = new AtomicInteger();
        this.files.onSaturated(told::incrementAndGet);
        for (int i = 0; i < ChunkFiles.MAX_UNWRITTEN; i++) {
            this.storeFailing(i, i);
        }
        this.storeFailing(0, -1);
        assertEquals(0, told.get());

        this.storeFailing(ChunkFiles.MAX_UNWRITTEN, ChunkFiles.MAX_UNWRITTEN);
        this.storeFailing(ChunkFiles.MAX_UNWRITTEN + 1, ChunkFiles.MAX_UNWRITTEN + 1);
        assertEquals(1, told.get());
        AtomicInteger toldLater = new AtomicInteger();
        this.files.onSaturated(toldLater::incrementAndGet);
        assertEquals(1, toldLater.get(), "who asks after that hears nothing");

        get(this.store(HELD, 7));
        assertInstanceOf(IOException.class, failure(this.files.synchronize(true)));
        for (int i = 0; i < ChunkFiles.MAX_UNWRITTEN + 2; i++) {
            this.assertReads(failing(i), i == 0 ? -1 : i);
            this.disk.failWrites(failing(i), 0);
        }

        get(this.files.synchronize(true));
        this.files.close();
        assertEquals(chunk(7), this.readWithMinecraft(HELD));
        for (int i = 0; i < ChunkFiles.MAX_UNWRITTEN + 2; i++) {
            assertEquals(chunk(i == 0 ? -1 : i), this.readWithMinecraft(failing(i)));
        }
        assertEquals(1, told.get());
    }

    /** Otherwise a disk that always fails could keep more than the limit, as long as some are being tried. */
    @Test
    void chunksThatAreTriedAgainStillCount() throws IOException {
        AtomicInteger told = new AtomicInteger();
        this.files.onSaturated(told::incrementAndGet);
        for (int i = 0; i < ChunkFiles.MAX_UNWRITTEN; i++) {
            this.storeFailing(i, i);
        }

        try (Gate gate = this.disk.holdWrite(failing(0))) {
            this.runRetries();
            Threads.await(gate.entered, "the failed write was not tried again");
            assertEquals(0, told.get());

            this.disk.failWrites(HELD, Integer.MAX_VALUE);
            failure(this.store(HELD, 1));
            assertEquals(1, told.get());
        }
        assertThrows(IOException.class, this.files::close);
    }

    @Test
    void writtenChunksMakeRoomForOthers() throws IOException {
        AtomicInteger told = new AtomicInteger();
        this.files.onSaturated(told::incrementAndGet);
        for (int i = 0; i < ChunkFiles.MAX_UNWRITTEN; i++) {
            this.storeFailing(i, i);
        }

        this.disk.failWrites(failing(0), 0);
        get(this.store(failing(0), 1));
        this.storeFailing(ChunkFiles.MAX_UNWRITTEN, 1);
        assertEquals(0, told.get());
        assertThrows(IOException.class, this.files::close);
    }

    /** With more than the limit, too: what can be written is, the rest is reported, and nothing comes after that. */
    @Test
    void closingASaturatedStorageEnds() throws IOException {
        for (int i = 0; i <= ChunkFiles.MAX_UNWRITTEN; i++) {
            this.storeFailing(i, i);
        }
        this.disk.failWrites(failing(1), 0);
        CompletableFuture<Void> last = this.store(HELD, 1);

        IOException failure = assertThrows(IOException.class, this.files::close);
        assertEquals(4, failure.getSuppressed().length, "not each region reported its loss");
        get(last);
        assertEquals(0, this.disk.openRegions());

        List<String> operations = this.disk.operations();
        this.runRetries();
        assertEquals(operations, this.disk.operations());
        assertEquals(0, this.disk.openRegions());
        assertNull(this.readWithMinecraft(failing(0)));
        assertEquals(chunk(1), this.readWithMinecraft(failing(1)));
        assertEquals(chunk(1), this.readWithMinecraft(HELD));
    }

    @Test
    void aFlushComesAfterTheWritesBeforeIt() {
        try (Gate gate = this.disk.holdWrite(HELD)) {
            this.store(HELD, 1);
            Threads.await(gate.entered, "the write did not begin");
            this.store(SAME_FILE, 2);
            CompletableFuture<Void> saved = this.files.synchronize(true);
            assertFalse(saved.isDone());

            gate.release();
            get(saved);
        }
        assertEquals(List.of("write 3 4", "write 31 0", "flush"), this.disk.operations());
    }

    /** The other file is flushed, too, and the next save starts afresh. */
    @Test
    void aFailedFlushFailsTheSave() {
        get(this.store(HELD, 1));
        get(this.store(OTHER_FILES.getFirst(), 1));
        this.disk.failFlushes(1);

        assertInstanceOf(IOException.class, failure(this.files.synchronize(true)));
        Threads.await(() -> this.countOperations("flush") == 2, "a file was not flushed");
        get(this.files.synchronize(true));
    }

    @Test
    void withoutAFlushTheSaveOnlyWrites() {
        this.store(HELD, 1);
        get(this.files.synchronize(false));
        assertEquals(List.of("write 3 4"), this.disk.operations());
    }

    /** It writes what is still waiting, also behind a slow encoder, and leaves nothing that could write later. */
    @Test
    void closingWritesEverything() throws IOException {
        this.files.close();
        this.files = this.files(SLOTS, this.threads);
        try (Gate gate = this.disk.holdWrite(HELD)) {
            this.store(HELD, 1);
            Threads.await(gate.entered, "the write did not begin");
            CountDownLatch encoder = new CountDownLatch(1);
            CompletableFuture<Void> encoded = this.files.store(SAME_FILE, () -> {
                Threads.await(encoder, "the encoder was not released");
                return chunk(2);
            });
            CompletableFuture<Void> other = this.store(OTHER_FILES.getFirst(), 3);

            CompletableFuture<Void> closing = this.closeOnThread();
            assertFalse(closing.isDone());

            encoder.countDown();
            gate.release();
            get(closing);
            assertTrue(encoded.isDone() && other.isDone(), "the close did not wait for the writes");
        }

        assertEquals(0, this.disk.openRegions());
        List<String> operations = this.disk.operations();
        assertInstanceOf(IOException.class, failure(this.store(HELD, 9)));
        assertInstanceOf(IOException.class, failure(this.files.read(HELD)));
        assertEquals(operations, this.disk.operations());
        assertEquals(chunk(1), this.readWithMinecraft(HELD));
        assertEquals(chunk(2), this.readWithMinecraft(SAME_FILE));
        assertEquals(chunk(3), this.readWithMinecraft(OTHER_FILES.getFirst()));
    }

    /** One of them fails at last, which the close reports, and the other chunks are in the file. */
    @Test
    void closingWaitsForAllHeldEncoders() throws IOException {
        this.encodeOnThreads(ChunkFiles.MAX_OPEN_FILES);
        IllegalStateException thrown = new IllegalStateException("a broken chunk");
        try (Gate first = new Gate(); Gate failing = new Gate()) {
            CompletableFuture<Void> firstStored = this.storeBehind(first, HELD, () -> chunk(1));
            CompletableFuture<Void> broken = this.storeBehind(failing, SAME_FILE, () -> {
                throw thrown;
            });
            CompletableFuture<Void> other = this.store(ALSO_SAME_FILE, 3);
            CompletableFuture<Void> closing = this.closeOnThread();

            get(other);
            first.release();
            get(firstStored);
            assertFalse(broken.isDone() || closing.isDone(), "the close did not wait for the second encoder");

            failing.release();
            assertEquals(thrown, failure(broken));
            assertEquals(thrown, failure(closing).getSuppressed()[0]);
        }

        assertEquals(0, this.disk.openRegions());
        this.awaitRegions(0);
        assertEquals(chunk(1), this.readWithMinecraft(HELD));
        assertNull(this.readWithMinecraft(SAME_FILE));
        assertEquals(chunk(3), this.readWithMinecraft(ALSO_SAME_FILE));
    }

    @Test
    void closingReportsWhatItCouldNotWrite() throws IOException {
        this.disk.failWrites(HELD, Integer.MAX_VALUE);
        failure(this.store(HELD, 1));
        this.store(SAME_FILE, 2);
        this.store(OTHER_FILES.getFirst(), 3);

        assertThrows(IOException.class, this.files::close);
        assertEquals(0, this.disk.openRegions());
        assertNull(this.readWithMinecraft(HELD));
        assertEquals(chunk(2), this.readWithMinecraft(SAME_FILE));
        assertEquals(chunk(3), this.readWithMinecraft(OTHER_FILES.getFirst()));
    }

    /** Names, sectors and external files, in both directions. */
    @Test
    void minecraftReadsTheFilesAndTheOtherWayRound() throws IOException {
        byte[] noise = new byte[1_500_000];
        new Random(1).nextBytes(noise);
        CompoundTag oversized = chunk(1);
        oversized.putByteArray("noise", noise);
        ChunkPos negative = new ChunkPos(-33, -1);
        try (RegionFileStorage minecraft = new RegionFileStorage(TestDisk.INFO, this.folder, false)) {
            minecraft.write(SAME_FILE, chunk(5));
            minecraft.write(HELD, oversized);
        }

        assertEquals(Optional.of(oversized), get(this.files.read(HELD)));
        this.assertReads(SAME_FILE, 5);
        get(this.files.store(negative, () -> oversized));
        get(this.store(HELD, 6));
        get(this.files.store(SAME_FILE, IOWorker.STORE_EMPTY));
        this.files.close();

        assertEquals(oversized, this.readWithMinecraft(negative));
        assertEquals(chunk(6), this.readWithMinecraft(HELD));
        assertNull(this.readWithMinecraft(SAME_FILE));
        try (Stream<Path> written = Files.list(this.folder)) {
            assertEquals(List.of("c.-33.-1.mcc", "r.-2.-1.mca", "r.0.0.mca"),
                    written.map(file -> file.getFileName().toString()).sorted().toList());
        }
    }

    /** A length that leaves the file is Minecraft's to find, and it only costs that one chunk. */
    @Test
    void aDamagedChunkIsMissingAndItsNeighboursAreNot() throws IOException {
        get(this.store(HELD, 1));
        get(this.store(SAME_FILE, 2));
        this.files.close();

        Path file = this.folder.resolve("r.0.0.mca");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer offset = ByteBuffer.allocate(Integer.BYTES);
            channel.read(offset, (HELD.x() + HELD.z() * 32L) * Integer.BYTES);
            long sector = offset.flip().getInt() >>> 8;
            channel.write(ByteBuffer.allocate(Integer.BYTES).putInt(Integer.MAX_VALUE).flip(), sector * 4096);
        }

        this.files = this.files(SLOTS, Runnable::run);
        assertEquals(Optional.empty(), get(this.files.read(HELD)));
        this.assertReads(SAME_FILE, 2);
    }

    @Test
    void asksForNoFileWhereThereIsNone() throws IOException {
        assertEquals(Optional.empty(), get(this.files.read(HELD)));
        assertTrue(get(this.files.findOldChunks(-1, 0, _ -> true)).isEmpty());
        get(this.files.synchronize(true));
        this.files.close();
        try (Stream<Path> written = Files.list(this.folder)) {
            assertEquals(0, written.count());
        }
    }

    /** Both those on the disk and those that still wait, in a region with negative coordinates. */
    @Test
    void findsOldChunksWhereverTheyAre() {
        get(this.store(new ChunkPos(-32, 0), 1));
        get(this.storeVersion(new ChunkPos(-31, 2), 10));
        get(this.storeVersion(new ChunkPos(-30, 2), 20));
        ChunkPos last = new ChunkPos(-1, 31);
        try (Gate gate = this.disk.holdWrite(new ChunkPos(-32, 1))) {
            this.storeVersion(new ChunkPos(-32, 1), 20);
            Threads.await(gate.entered, "the write did not begin");
            this.storeVersion(last, 10);
            CompletableFuture<BitSet> old = this.files.findOldChunks(-1, 0,
                    chunk -> chunk.getIntOr("DataVersion", 0) == 10);
            gate.release();

            BitSet expected = new BitSet();
            expected.set(2 * 32 + 1);
            expected.set(31 * 32 + 31);
            assertEquals(expected, get(old));
        }
    }

    /** It has what was stored before it, and what comes later neither holds nor changes the answer. */
    @Test
    void aSearchWaitsForTheEncodersBeforeIt() throws IOException {
        this.encodeOnThreads(ChunkFiles.MAX_OPEN_FILES);
        CompoundTag oldChunk = new CompoundTag();
        oldChunk.putInt("DataVersion", 10);
        get(this.files.store(SAME_FILE, () -> oldChunk));
        get(this.files.store(ALSO_SAME_FILE, () -> oldChunk));
        try (Gate before = new Gate(); Gate later = new Gate()) {
            CompletableFuture<Void> held = this.storeBehind(before, HELD, () -> oldChunk);
            CompletableFuture<BitSet> old = this.files.findOldChunks(0, 0,
                    chunk -> chunk.getIntOr("DataVersion", 0) == 10);
            CompletableFuture<Void> laterStored = this.storeBehind(later, ALSO_SAME_FILE, () -> chunk(1));
            assertEquals(Optional.of(oldChunk), get(this.files.read(SAME_FILE)));
            assertFalse(held.isDone() || old.isDone(), "the search passed the store before it");

            before.release();
            BitSet expected = new BitSet();
            for (ChunkPos pos : List.of(HELD, SAME_FILE, ALSO_SAME_FILE)) {
                expected.set(pos.z() * ChunkPos.REGION_SIZE + pos.x());
            }
            assertEquals(expected, get(old));
            assertFalse(laterStored.isDone());
        }
    }

    private CompletableFuture<Void> storeVersion(ChunkPos pos, int version) {
        CompoundTag chunk = new CompoundTag();
        chunk.putInt("DataVersion", version);
        return this.files.store(pos, () -> chunk);
    }

    /** One that is asked for again is simply opened again. */
    @Test
    void unusedFilesAreClosed() {
        int regions = ChunkFiles.MAX_OPEN_FILES + 20;
        for (int i = 0; i < regions; i++) {
            get(this.store(new ChunkPos(i * ChunkPos.REGION_SIZE, 0), i));
        }
        Threads.await(() -> this.disk.openRegions() <= ChunkFiles.MAX_OPEN_FILES, "too many files stay open");
        for (int i = 0; i < regions; i++) {
            this.assertReads(new ChunkPos(i * ChunkPos.REGION_SIZE, 0), i);
        }
        Threads.await(() -> this.disk.openRegions() <= ChunkFiles.MAX_OPEN_FILES, "too many files stay open");
    }

    @Test
    void usedFilesStayOpenWhileUnusedOnesRetire() throws IOException {
        int maxOpenFiles = 4;
        this.keepFewFiles(maxOpenFiles);
        this.useOtherFiles(0, 1);
        get(this.store(HELD, 1));
        this.useOtherFiles(1, 3);
        this.assertReads(HELD, 1);
        this.useOtherFiles(4, 2);

        this.assertReads(HELD, 1);
        assertEquals(1, this.disk.openings(HELD));
        this.awaitRegions(maxOpenFiles);
        assertEquals(maxOpenFiles, this.disk.openRegions());
    }

    @Test
    void aRetiredFileIsUsedAgain() throws IOException {
        this.keepFewFiles(FEW_FILES);
        get(this.store(HELD, 1));
        this.useOtherFiles(0, 2);
        this.awaitRegions(FEW_FILES);

        this.assertReads(HELD, 1);
        get(this.store(HELD, 2));
        assertEquals(2, this.disk.openings(HELD));

        this.useOtherFiles(2, 20);
        this.awaitRegions(FEW_FILES);
        this.files.close();
        assertEquals(chunk(2), this.readWithMinecraft(HELD));
    }

    /** It is told to close its file meanwhile, and what comes after that is still answered in order. */
    @Test
    void aHeldFileStaysWhileOthersRetire() throws IOException {
        this.keepFewFiles(FEW_FILES);
        try (Gate gate = this.disk.holdWrite(HELD)) {
            CompletableFuture<Void> held = this.store(HELD, 1);
            Threads.await(gate.entered, "the write did not begin");
            this.useOtherFiles(0, 20);
            this.awaitRegions(FEW_FILES + 1);

            CompletableFuture<Optional<CompoundTag>> read = this.files.read(HELD);
            CompletableFuture<Void> sameFile = this.store(SAME_FILE, 2);
            assertFalse(held.isDone() || read.isDone() || sameFile.isDone());

            gate.release();
            get(held);
            assertEquals(Optional.of(chunk(1)), get(read));
            get(sameFile);
        }
        this.assertReads(SAME_FILE, 2);
        this.awaitRegions(FEW_FILES);
    }

    /** The file needs no encoder to be closed. What is held opens it again, and only then can its region retire. */
    @Test
    void aFileIsClosedWhileAnEncoderIsHeld() throws IOException {
        this.encodeOnThreads(FEW_FILES);
        get(this.store(SAME_FILE, 1));
        try (Gate gate = new Gate()) {
            CompletableFuture<Void> held = this.storeBehind(gate, HELD, () -> chunk(2));
            this.useOtherFiles(0, 20);
            Threads.await(() -> this.disk.openRegions() == FEW_FILES, "the file was not closed");
            this.awaitRegions(FEW_FILES + 1);
            assertFalse(held.isDone());

            gate.release();
            get(held);
        }
        assertEquals(2, this.disk.openings(HELD));
        this.assertReads(HELD, 2);
        this.assertReads(SAME_FILE, 1);
        this.useOtherFiles(20, 20);
        this.awaitRegions(FEW_FILES);
    }

    /** All of these come after it was decided to close the file, and before it can retire. */
    @Test
    void requestsDuringTheLastCloseKeepTheirOrder() throws IOException {
        this.keepFewFiles(FEW_FILES);
        get(this.store(HELD, 1));
        try (Gate gate = this.disk.holdClose(HELD)) {
            this.useOtherFiles(0, 2);
            Threads.await(gate.entered, "the file was not closed");

            CompletableFuture<Optional<CompoundTag>> before = this.files.read(HELD);
            CompletableFuture<Void> stored = this.store(HELD, 2);
            CompletableFuture<Optional<CompoundTag>> after = this.files.read(HELD);
            CompletableFuture<Void> saved = this.files.synchronize(true);
            assertFalse(before.isDone() || stored.isDone() || after.isDone() || saved.isDone());

            gate.release();
            assertEquals(Optional.of(chunk(1)), get(before));
            assertEquals(Optional.of(chunk(2)), get(after));
            get(saved);
            assertTrue(stored.isDone(), "the save did not wait for the write");
        }

        // The save used the others, too, and while it does, none of them has to retire.
        this.useOtherFiles(2, 20);
        this.awaitRegions(FEW_FILES);
    }

    @Test
    void closingWaitsForAFileThatIsAboutToRetire() throws IOException {
        this.keepFewFiles(FEW_FILES);
        get(this.store(HELD, 1));
        try (Gate gate = this.disk.holdClose(HELD)) {
            this.useOtherFiles(0, 2);
            Threads.await(gate.entered, "the file was not closed");
            CompletableFuture<Void> stored = this.store(HELD, 2);

            CompletableFuture<Void> closing = this.closeOnThread();
            assertFalse(closing.isDone());

            gate.release();
            get(closing);
            assertTrue(stored.isDone(), "the close did not wait for the write");
        }

        this.awaitRegions(0);
        assertEquals(0, this.disk.openRegions());
        assertInstanceOf(IOException.class, failure(this.store(HELD, 3)));
        assertEquals(chunk(2), this.readWithMinecraft(HELD));
    }

    /** Without a file, its region still has the only copy of the chunk. */
    @Test
    void aFailedWriteKeepsItsRegionUntilItSucceeds() throws IOException {
        this.keepFewFiles(FEW_FILES);
        this.disk.failWrites(HELD, 1);
        failure(this.store(HELD, 1));
        this.useOtherFiles(0, 20);
        Threads.await(() -> this.disk.openRegions() == FEW_FILES, "the file was not closed");
        this.awaitRegions(FEW_FILES + 1);
        this.assertReads(HELD, 1);

        get(this.files.synchronize(true));
        this.useOtherFiles(20, 20);
        this.awaitRegions(FEW_FILES);
        this.assertReads(HELD, 1);
        this.files.close();
        assertEquals(chunk(1), this.readWithMinecraft(HELD));
    }

    @Test
    void aFailedCloseKeepsItsRegionUntilASaveReportsIt() throws IOException {
        this.keepFewFiles(FEW_FILES);
        get(this.store(HELD, 1));
        this.disk.failCloses(HELD, 1);
        this.useOtherFiles(0, 20);
        Threads.await(() -> this.disk.openRegions() == FEW_FILES, "the file was not closed");
        this.awaitRegions(FEW_FILES + 1);

        assertInstanceOf(IOException.class, failure(this.files.synchronize(true)));
        this.awaitRegions(FEW_FILES);
        get(this.files.synchronize(true));
        this.assertReads(HELD, 1);
    }

    @Test
    void aFailedEncoderKeepsItsRegionUntilASaveReportsIt() {
        IllegalStateException thrown = new IllegalStateException("a broken chunk");
        assertEquals(thrown, failure(this.files.store(HELD, () -> {
            throw thrown;
        })));
        assertEquals(1, this.files.regionCount());
        assertEquals(thrown, failure(this.files.synchronize(true)));
        this.awaitRegions(0);
    }

    /** As for a thread that got hold of it just before. Its slot runs on this thread, so it has retired at once. */
    @Test
    void aRetiredRegionTakesNothing() {
        RegionQueue region = new RegionQueue(this.files, new DiskSlots(1, Runnable::run), 0, 0);
        get(region.store(HELD, CompletableFuture.completedFuture(chunk(1))));
        region.release();
        assertEquals(0, this.disk.openRegions());

        assertNull(region.store(HELD, CompletableFuture.completedFuture(chunk(2))));
        assertNull(region.read(HELD));
        assertNull(region.scan(HELD, new CollectFields(new FieldSelector(IntTag.TYPE, "value"))));
        assertNull(region.findOldChunks(_ -> true));
        get(region.synchronize(true));
        get(region.close());

        assertEquals(1, this.disk.openings(HELD));
        this.assertReads(HELD, 1);
    }

    /** With more files in use than may stay open, they retire all the time while others ask for them. */
    @Test
    void threadsReadTheirOwnWritesWhileFilesRetire() throws IOException {
        this.keepFewFiles(FEW_FILES);
        int regions = 6;
        int rounds = 150;
        Threads.runTogether(4, LIMIT, index -> {
            for (int i = 0; i < rounds; i++) {
                ChunkPos pos = new ChunkPos(i % regions * ChunkPos.REGION_SIZE + index, -1);
                CompletableFuture<Void> stored = this.store(pos, i);
                this.assertReads(pos, i);
                if (i % 10 == index) {
                    get(this.files.synchronize(true));
                    assertTrue(stored.isDone(), "the save did not wait for the write");
                }
            }
        });

        this.useOtherFiles(0, 20);
        this.awaitRegions(FEW_FILES);
        for (int index = 0; index < 4; index++) {
            for (int i = rounds - regions; i < rounds; i++) {
                this.assertReads(new ChunkPos(i % regions * ChunkPos.REGION_SIZE + index, -1), i);
            }
        }
    }
}
