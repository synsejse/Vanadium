package com.synsenetwork.vanadium.storage;

import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Minecraft's region files in a directory, of which a test can hold or fail single operations. Any thread. */
final class TestDisk implements ChunkFiles.Opener {
    static final RegionStorageInfo INFO = new RegionStorageInfo("test", Level.OVERWORLD, "chunk");

    /** One operation that has begun and waits to be let go. */
    static final class Gate implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void pass() {
            this.entered.countDown();
            Threads.await(this.released, "a held operation was not released");
        }

        void release() {
            this.released.countDown();
        }

        /** Also when a check fails, or its thread would stay. */
        @Override
        public void close() {
            this.release();
        }
    }

    private final class Region implements RegionAccess {
        private final RegionAccess vanilla =
                new VanillaRegion(new RegionFileStorage(INFO, TestDisk.this.folder, false));

        /** The packed region position, or null before the first operation on a chunk. */
        private @Nullable Long key;

        private void use(ChunkPos pos) {
            if (this.key != null) {
                return;
            }
            this.key = regionKey(pos);
            TestDisk.this.openings.merge(this.key, 1, Integer::sum);
            if (TestDisk.this.users.putIfAbsent(this.key, this) != null) {
                TestDisk.this.doubleOpenings.incrementAndGet();
            }
        }

        @Override
        public @Nullable CompoundTag read(ChunkPos pos) throws IOException {
            this.use(pos);
            return this.run(() -> this.vanilla.read(pos));
        }

        @Override
        public void scan(ChunkPos pos, StreamTagVisitor visitor) throws IOException {
            this.use(pos);
            this.run(() -> {
                this.vanilla.scan(pos, visitor);
                return null;
            });
        }

        @Override
        public void write(ChunkPos pos, @Nullable CompoundTag data) throws IOException {
            this.use(pos);
            this.run(() -> {
                TestDisk.this.operations.add("write " + pos.x() + " " + pos.z());
                TestDisk.this.writes.merge(regionKey(pos), 1, Integer::sum);
                Gate gate = TestDisk.this.heldWrites.remove(pos);
                if (gate != null) {
                    gate.pass();
                }
                failIfDue(TestDisk.this.failingWrites.get(pos), "no write");
                this.vanilla.write(pos, data);
                return null;
            });
        }

        @Override
        public void flush() throws IOException {
            this.run(() -> {
                TestDisk.this.operations.add("flush");
                failIfDue(TestDisk.this.failingFlushes, "no flush");
                this.vanilla.flush();
                return null;
            });
        }

        @Override
        public void close() throws IOException {
            Gate gate = this.key == null ? null : TestDisk.this.heldCloses.remove(this.key);
            if (gate != null) {
                gate.pass();
            }

            try {
                this.vanilla.close();
            } finally {
                if (this.key != null) {
                    TestDisk.this.users.remove(this.key, this);
                }
                TestDisk.this.openRegions.decrementAndGet();
            }
            failIfDue(this.key == null ? null : TestDisk.this.failingCloses.get(this.key), "no close");
        }

        private <T> @Nullable T run(Operation<T> operation) throws IOException {
            TestDisk.this.mostRunning.accumulateAndGet(TestDisk.this.running.incrementAndGet(), Math::max);
            try {
                return operation.run();
            } finally {
                TestDisk.this.running.decrementAndGet();
            }
        }
    }

    @FunctionalInterface
    private interface Operation<T> {
        @Nullable T run() throws IOException;
    }

    private final Path folder;

    /** Writes, as {@code write x z}, and flushes, in the order in which they began. */
    private final Queue<String> operations = new ConcurrentLinkedQueue<>();

    private final Map<ChunkPos, Gate> heldWrites = new ConcurrentHashMap<>();

    /** By packed region position, as are all that follow with a {@code Long}. */
    private final Map<Long, Gate> heldCloses = new ConcurrentHashMap<>();

    /** Who has the file open. */
    private final Map<Long, Region> users = new ConcurrentHashMap<>();
    private final Map<Long, Integer> openings = new ConcurrentHashMap<>();

    /** That have begun, also if they failed. */
    private final Map<Long, Integer> writes = new ConcurrentHashMap<>();
    private final AtomicInteger doubleOpenings = new AtomicInteger();

    /** How many more fail. */
    private final Map<ChunkPos, AtomicInteger> failingWrites = new ConcurrentHashMap<>();
    private final Map<Long, AtomicInteger> failingCloses = new ConcurrentHashMap<>();
    private final AtomicInteger failingFlushes = new AtomicInteger();

    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger mostRunning = new AtomicInteger();
    private final AtomicInteger openRegions = new AtomicInteger();

    TestDisk(Path folder) {
        this.folder = folder;
    }

    private static Long regionKey(ChunkPos pos) {
        return ChunkPos.pack(pos.getRegionX(), pos.getRegionZ());
    }

    private static void failIfDue(@Nullable AtomicInteger failures, String message) throws IOException {
        if (failures != null && failures.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
            throw new IOException(message);
        }
    }

    @Override
    public RegionAccess open() {
        this.openRegions.incrementAndGet();
        return new Region();
    }

    /** Holds the chunk's next write. */
    Gate holdWrite(ChunkPos pos) {
        Gate gate = new Gate();
        this.heldWrites.put(pos, gate);
        return gate;
    }

    /** Holds the next close of the chunk's file. */
    Gate holdClose(ChunkPos pos) {
        Gate gate = new Gate();
        this.heldCloses.put(regionKey(pos), gate);
        return gate;
    }

    void failWrites(ChunkPos pos, int count) {
        this.failingWrites.put(pos, new AtomicInteger(count));
    }

    /** Of the chunk's file. What was written is in it nevertheless. */
    void failCloses(ChunkPos pos, int count) {
        this.failingCloses.put(regionKey(pos), new AtomicInteger(count));
    }

    void failFlushes(int count) {
        this.failingFlushes.set(count);
    }

    List<String> operations() {
        return List.copyOf(this.operations);
    }

    /** How many writes have begun in all files but the chunk's. */
    int writesToOtherFiles(ChunkPos pos) {
        int count = 0;
        for (Map.Entry<Long, Integer> file : this.writes.entrySet()) {
            if (!file.getKey().equals(regionKey(pos))) {
                count += file.getValue();
            }
        }
        return count;
    }

    /** At a time, and of any file. */
    int mostRunning() {
        return this.mostRunning.get();
    }

    int openRegions() {
        return this.openRegions.get();
    }

    /** How often the chunk's file was opened. */
    int openings(ChunkPos pos) {
        return this.openings.getOrDefault(regionKey(pos), 0);
    }

    /** How often a file was opened that was open already. */
    int doubleOpenings() {
        return this.doubleOpenings.get();
    }
}
