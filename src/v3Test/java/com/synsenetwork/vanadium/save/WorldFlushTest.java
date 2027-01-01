package com.synsenetwork.vanadium.save;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.storage.ChunkFiles;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a flush ends and what it says then, with parts that the test controls and with real region files. What the
 * server copies is for the live suite.
 */
@Timeout(60)
final class WorldFlushTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private static final RegionStorageInfo INFO = new RegionStorageInfo("test", Level.OVERWORLD, "chunk");

    /** In different region files. */
    private static final ChunkPos HELD = new ChunkPos(3, 4);
    private static final ChunkPos OTHER = new ChunkPos(-40, 70);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private final List<String> calls = new ArrayList<>();
    private final TestPart first = new TestPart("first", this.calls);
    private final TestPart second = new TestPart("second", this.calls);
    private final WorldFlush flush = new WorldFlush(List.of(this.first, this.second));

    @TempDir
    private Path folder;

    private static boolean advance(WorldFlush flush) {
        return flush.advance(System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
    }

    private boolean advance() {
        return advance(this.flush);
    }

    /** Else what one part has written could be newer than what another one copies. */
    @Test
    void allPartsCopyBeforeAnyIsToFinish() {
        this.flush.begin();
        assertEquals(List.of("begin first", "begin second"), this.calls);
        assertFalse(this.advance());
        assertEquals(List.of("begin first", "begin second", "finish first", "finish second"), this.calls);

        assertFalse(this.advance());
        assertEquals(4, this.calls.size(), "a part was asked twice");
    }

    @Test
    void itEndsWithTheLastWrite() {
        this.flush.begin();
        this.second.writes.complete(null);
        assertFalse(this.advance());
        assertEquals(List.of("first"), this.flush.unfinished());

        this.first.writes.complete(null);
        assertTrue(this.advance());
        assertEquals(List.of(), this.flush.unfinished());
        assertEquals(List.of(), this.flush.failed());
    }

    /** Writes that were asked to finish too early would not include the late copy. */
    @Test
    void aLateCopyIsPartOfTheWrites() {
        this.first.copiesLeft = 2;
        this.first.writes.complete(null);
        this.second.writes.complete(null);
        this.flush.begin();

        assertFalse(this.advance());
        assertFalse(this.advance());
        assertFalse(this.calls.contains("finish first"));
        assertEquals(List.of("first"), this.flush.unfinished(), "the other part waited for the late copy");
        assertTrue(this.advance());
        assertTrue(this.calls.contains("finish first"));
        assertEquals(List.of(), this.flush.failed());
    }

    @Test
    void aFailedPartFailsTheFlushAndNotTheOthers() {
        TestPart begin = new TestPart("begin", this.calls);
        begin.beginFailure = new IllegalStateException("the test fails the begin");
        TestPart copy = new TestPart("copy", this.calls);
        copy.copyFailure = new IllegalStateException("the test fails the copy");
        TestPart write = new TestPart("write", this.calls);
        write.writes.completeExceptionally(new IOException("the test fails the write"));
        WorldFlush failing = new WorldFlush(List.of(begin, copy, write, this.second));

        failing.begin();
        assertFalse(advance(failing), "the flush ended before the part that works");
        assertEquals(List.of("begin", "copy", "write"), failing.failed());
        assertEquals(List.of("second"), failing.unfinished());
        assertFalse(this.calls.contains("finish begin"), "a part without its copies was asked for its writes");

        this.second.writes.complete(null);
        assertTrue(advance(failing));
        assertEquals(List.of("begin", "copy", "write"), failing.failed());
    }

    /** The writes end on other threads, in any order, while the server thread looks. */
    @Test
    void writesThatEndMeanwhileAreNeitherMissedNorInvented() {
        int parts = 16;
        for (int round = 0; round < 200; round++) {
            List<TestPart> racing = new ArrayList<>();
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < parts; i++) {
                racing.add(new TestPart("part " + i, new ArrayList<>()));
                if (i % 3 == 0) {
                    expected.add("part " + i);
                }
            }
            WorldFlush raced = new WorldFlush(List.copyOf(racing));
            raced.begin();

            Threads.runTogether(3, LIMIT, index -> {
                if (index == 0) {
                    while (!advance(raced)) {
                        Thread.onSpinWait();
                    }
                    assertTrue(racing.stream().allMatch(part -> part.writes.isDone()), "the flush ended too early");
                    return;
                }
                for (int i = index - 1; i < parts; i += 2) {
                    if (i % 3 == 0) {
                        racing.get(i).writes.completeExceptionally(new IOException("the test fails this write"));
                    } else {
                        racing.get(i).writes.complete(null);
                    }
                }
            });
            assertEquals(expected, raced.failed());
        }
    }

    /** One file waits, and the other storage's chunk is on the disk before it goes on. */
    @Test
    void aHeldRegionFileOnlyHoldsTheEnd() throws IOException {
        CountDownLatch released = new CountDownLatch(1);
        ChunkFiles heldFiles = new ChunkFiles(INFO, this.folder.resolve("held"), false);
        ChunkFiles otherFiles = new ChunkFiles(INFO, this.folder.resolve("other"), false);
        try {
            WorldFlush held = new WorldFlush(List.of(
                    new StoredChunk("held", heldFiles, () -> heldFiles.store(HELD, () -> {
                        Threads.await(released, "the held chunk was not released");
                        return data(1);
                    })),
                    new StoredChunk("other", otherFiles, () -> otherFiles.store(OTHER, () -> data(2)))));
            held.begin();
            Threads.await(() -> {
                assertFalse(advance(held), "the flush ended before the held file");
                return held.unfinished().equals(List.of("held"));
            }, "the other file waited for the held one");
            assertEquals(data(2), readCopy("other", OTHER));

            released.countDown();
            Threads.await(() -> advance(held), "the flush did not end");
            assertEquals(List.of(), held.failed());
            assertEquals(data(1), readCopy("held", HELD));
        } finally {
            released.countDown();
            heldFiles.close();
            otherFiles.close();
        }
    }

    /** What never became a pending write fails one flush. The next one has nothing to hide. */
    @Test
    void aChunkThatCannotBeEncodedFailsTheFlush() throws IOException {
        try (ChunkFiles files = new ChunkFiles(INFO, this.folder.resolve("failing"), false)) {
            WorldFlush failing = new WorldFlush(List.of(new StoredChunk("failing", files,
                    () -> files.store(HELD, () -> {
                        throw new IllegalStateException("the test fails this chunk");
                    }))));
            failing.begin();
            Threads.await(() -> advance(failing), "the failed flush did not end");
            assertEquals(List.of("failing"), failing.failed());

            WorldFlush next = new WorldFlush(List.of(new StoredChunk("next", files,
                    () -> files.store(HELD, () -> data(3)))));
            next.begin();
            Threads.await(() -> advance(next), "the next flush did not end");
            assertEquals(List.of(), next.failed());
            assertEquals(data(3), readCopy("failing", HELD));
        }
    }

    private record StoredChunk(String name, ChunkFiles files, Runnable store) implements FlushPart {
        @Override
        public void begin() {
            this.store.run();
        }

        @Override
        public CompletableFuture<?> finishWrites() {
            return this.files.synchronize(true);
        }
    }

    private static CompoundTag data(int value) {
        CompoundTag data = new CompoundTag();
        data.putInt("value", value);
        return data;
    }

    /** With Minecraft's own reader, on a copy, because it also pads a file when it closes it. */
    private CompoundTag readCopy(String storage, ChunkPos pos) throws IOException {
        String file = "r." + pos.getRegionX() + "." + pos.getRegionZ() + ".mca";
        Path copies = Files.createTempDirectory(this.folder, "copies");
        Files.copy(this.folder.resolve(storage).resolve(file), copies.resolve(file));
        try (RegionFileStorage reader = new RegionFileStorage(INFO, copies, false)) {
            return Objects.requireNonNull(reader.read(pos), "the chunk is not in its file");
        }
    }
}
