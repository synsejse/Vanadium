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
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

    /** Two in one region, and others in regions on all sides of the origin. */
    private static final ChunkPos HELD = new ChunkPos(3, 4);
    private static final ChunkPos SAME_FILE = new ChunkPos(31, 0);
    private static final List<ChunkPos> OTHER_FILES =
            List.of(new ChunkPos(32, 0), new ChunkPos(-1, 0), new ChunkPos(0, -1), new ChunkPos(-33, -32));

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @TempDir
    private Path folder;

    private final ExecutorService threads = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());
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
    }

    /** @param encoders run at once in most tests, so that the order in which a file gets to its work is known */
    private ChunkFiles files(int slots, Executor encoders) {
        return new ChunkFiles("test", this.disk, new DiskSlots(slots, this.threads), encoders);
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

            CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> {
                try {
                    this.files.close();
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }, this.threads);
            Threads.await(this.files::isClosed, "the close did not begin");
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
}
