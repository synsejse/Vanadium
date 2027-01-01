package com.synsenetwork.vanadium.storage;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The region files of one kind of chunk data in one level. Each has a {@link RegionQueue}, so what takes long in one
 * file doesn't delay the others, and a chunk that is slow to encode only delays what needs it. What is in the files,
 * and how, stays Minecraft's.
 *
 * <p>A chunk that can't be written stays in memory until it can or the storage closes. With too many of them whoever
 * has asked for it with {@link #onSaturated} has to end what changes the chunks.
 *
 * <p>Any thread. Only {@link #close} waits.
 */
public final class ChunkFiles implements AutoCloseable {
    /** Makes what accesses one file. Opens nothing yet. */
    @FunctionalInterface
    interface Opener {
        RegionAccess open();
    }

    /** As many as Minecraft keeps open. */
    static final int MAX_OPEN_FILES = 256;

    /**
     * Chunks that are kept in memory after a failed write. With more of them the storage is saturated, and none is
     * dropped for it. Chosen, not measured.
     */
    public static final int MAX_UNWRITTEN = 512;

    /** From a region's first failed write to the next attempt. Each failure logs an error. Chosen, not measured. */
    private static final long RETRY_MINUTES = 1;

    private static final CompletableFuture<@Nullable CompoundTag> DELETED = CompletableFuture.completedFuture(null);

    private final String name;
    private final Opener opener;
    private final DiskSlots slots;
    private final Executor encoders;
    private final Executor retries;
    private final int maxOpenFiles;

    /**
     * By packed region position. One without a file, work and failures to report retires and leaves, so these are the
     * open files and what is busy or failed.
     */
    private final Map<Long, RegionQueue> regions = new ConcurrentHashMap<>();

    /** The regions with a file, except for those that have been told to close it. Roughly the longest unused first. */
    private final Queue<RegionQueue> open = new ConcurrentLinkedQueue<>();
    private final AtomicInteger openCount = new AtomicInteger();

    /** Chunks whose last write has failed, in all regions. */
    private final AtomicInteger unwritten = new AtomicInteger();

    /** Done once there were too many of them, and for good. */
    private final CompletableFuture<Void> saturated = new CompletableFuture<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** @param sync whether each write waits for the device */
    public ChunkFiles(RegionStorageInfo info, Path folder, boolean sync) {
        this(folder.toString(), () -> new VanillaRegion(new RegionFileStorage(info, folder, sync)), DiskSlots.SHARED,
                Util.backgroundExecutor(),
                CompletableFuture.delayedExecutor(RETRY_MINUTES, TimeUnit.MINUTES, Util.ioPool()), MAX_OPEN_FILES);
    }

    /**
     * @param name         for messages
     * @param encoders     run the suppliers of chunk data
     * @param retries      runs what tries failed writes again, each after a delay
     * @param maxOpenFiles at least 2. Fewer than {@link #MAX_OPEN_FILES} only in tests
     */
    ChunkFiles(String name, Opener opener, DiskSlots slots, Executor encoders, Executor retries, int maxOpenFiles) {
        this.name = name;
        this.opener = opener;
        this.slots = slots;
        this.encoders = encoders;
        this.retries = retries;
        this.maxOpenFiles = maxOpenFiles;
    }

    /**
     * Everything that is asked later sees this data.
     *
     * @param data may wait, and may return null to delete the chunk. Nobody may change what it returns
     * @return done once this or newer data is in the file
     */
    public CompletableFuture<Void> store(ChunkPos pos, Supplier<@Nullable CompoundTag> data) {
        if (this.isClosed()) {
            return CompletableFuture.failedFuture(this.closedFailure());
        }

        // A level's chunks wait for their encoder in there, which must not take a slot or hold the chunk's neighbours.
        CompletableFuture<@Nullable CompoundTag> encoded = data == IOWorker.STORE_EMPTY ? DELETED
                : CompletableFuture.supplyAsync(data, this.encoders);
        return this.ask(pos.getRegionX(), pos.getRegionZ(), region -> region.store(pos, encoded));
    }

    /** What it returns belongs to the caller. */
    public CompletableFuture<Optional<CompoundTag>> read(ChunkPos pos) {
        return this.ask(pos.getRegionX(), pos.getRegionZ(), region -> region.read(pos));
    }

    /** Shows the chunk to the visitor, on another thread. If there is none, it is done without that. */
    public CompletableFuture<Void> scan(ChunkPos pos, StreamTagVisitor visitor) {
        return this.ask(pos.getRegionX(), pos.getRegionZ(), region -> region.scan(pos, visitor));
    }

    /**
     * @param isOld gets a chunk's {@code DataVersion} and {@code blending_data}
     * @return the indices {@code z * 32 + x} within the region. A chunk that can't be read isn't among them
     */
    public CompletableFuture<BitSet> findOldChunks(int regionX, int regionZ, Predicate<CompoundTag> isOld) {
        return this.ask(regionX, regionZ, region -> region.findOldChunks(isOld));
    }

    /**
     * Done once all that was stored before is written, and fails if some of it isn't, also because of an earlier
     * failure.
     *
     * @param flush whether the device has to have it, too
     */
    public CompletableFuture<Void> synchronize(boolean flush) {
        List<CompletableFuture<Void>> synchronizing = new ArrayList<>();
        for (RegionQueue region : this.regions.values()) {
            if (!region.isSettled()) {
                synchronizing.add(region.synchronize(flush));
            }
        }
        return CompletableFuture.allOf(synchronizing.toArray(CompletableFuture<?>[]::new));
    }

    /**
     * Has the action run once, as soon as more than {@link #MAX_UNWRITTEN} chunks are kept after failed writes. If that
     * has happened already, it runs now. The storage still takes and keeps everything.
     *
     * @param action must not wait. It can run on a thread that writes
     */
    public void onSaturated(Runnable action) {
        this.saturated.thenRun(action);
    }

    /**
     * Waits until everything that was stored is written and all files are closed. What is asked later fails. Calling it
     * again does nothing.
     *
     * @throws IOException if something could not be written. All other files are closed nevertheless
     */
    @Override
    public void close() throws IOException {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }

        List<CompletableFuture<Void>> closing = new ArrayList<>();
        for (RegionQueue region : this.regions.values()) {
            closing.add(region.close());
        }

        IOException failure = null;
        for (CompletableFuture<Void> region : closing) {
            try {
                region.join();
            } catch (CompletionException e) {
                if (failure == null) {
                    failure = new IOException("Not everything could be written to " + this);
                }
                failure.addSuppressed(e.getCause());
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    boolean isClosed() {
        return this.closed.get();
    }

    IOException closedFailure() {
        return new IOException(this + " is closed");
    }

    RegionAccess open() {
        return this.opener.open();
    }

    /**
     * For a region that had no file. If there are too many, others that weren't used lately close theirs, each in its
     * own slot. Until they have, there are more.
     */
    void noteOpen(RegionQueue opened) {
        this.open.add(opened);
        this.openCount.incrementAndGet();

        // The first round may find all of them used, and the second one doesn't, except for those used meanwhile.
        for (int i = 0; i < 2 * this.maxOpenFiles && this.openCount.get() > this.maxOpenFiles; i++) {
            RegionQueue candidate = this.open.poll();
            if (candidate == null) {
                return;
            }
            if (candidate != opened && !candidate.forgetUse()) {
                this.openCount.decrementAndGet();
                candidate.release();
            } else {
                this.open.add(candidate);
            }
        }
    }

    void retryLater(Runnable retry) {
        this.retries.execute(retry);
    }

    /** For a chunk whose last write had not failed. The region keeps its data already. */
    void noteUnwritten() {
        if (this.unwritten.incrementAndGet() > MAX_UNWRITTEN) {
            this.saturated.complete(null);
        }
    }

    /** For chunks that are written, or given up by a region that closes. */
    void forgetUnwritten(int count) {
        this.unwritten.addAndGet(-count);
    }

    /** For one that has retired. Does nothing if another one has its place already. */
    void forget(int regionX, int regionZ, RegionQueue retired) {
        this.regions.remove(ChunkPos.pack(regionX, regionZ), retired);
    }

    /** How many regions it keeps something about. Only for tests. */
    int regionCount() {
        return this.regions.size();
    }

    /** @param request returns null if the region has retired, and then another one is asked */
    private <T> CompletableFuture<T> ask(int regionX, int regionZ,
            Function<RegionQueue, @Nullable CompletableFuture<T>> request) {
        while (true) {
            RegionQueue region = this.region(regionX, regionZ);
            CompletableFuture<T> answer = request.apply(region);
            if (answer != null) {
                return answer;
            }
            // Its last thread does that, too, but nobody waits for it here.
            this.forget(regionX, regionZ, region);
        }
    }

    private RegionQueue region(int regionX, int regionZ) {
        Long key = ChunkPos.pack(regionX, regionZ);
        RegionQueue region = this.regions.get(key);
        if (region != null) {
            return region;
        }

        RegionQueue created = new RegionQueue(this, this.slots, regionX, regionZ);
        RegionQueue first = this.regions.putIfAbsent(key, created);
        return first == null ? created : first;
    }

    @Override
    public String toString() {
        return this.name;
    }
}
