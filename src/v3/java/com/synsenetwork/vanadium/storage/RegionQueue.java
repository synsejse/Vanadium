package com.synsenetwork.vanadium.storage;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.world.level.ChunkPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.BitSet;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * All that is asked of one region file, in the order in which it was asked, and the chunks that still have to be
 * written to it. The file belongs to whoever runs {@link #runNext}, which {@link DiskSlots} never does twice at a time.
 *
 * <p>As in Minecraft, a store is done with as soon as its data is here, and requests go before writes. So the chunk's
 * next store replaces data that hasn't been written yet, and whoever reads it gets the newest. Data that couldn't be
 * written stays readable, too, and is tried again when a save is flushed, when the storage closes and when another
 * write to the file succeeds.
 *
 * <p>It retires once it has no file, no work and no failure to report. It takes nothing from then on, and
 * {@link ChunkFiles} makes another one when the file is needed again. As its own file is closed by then and all that it
 * took is done, the two can't get in each other's way.
 *
 * <p>Requests come from any thread and never wait.
 */
final class RegionQueue {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private static final int CHUNKS = ChunkPos.REGION_SIZE * ChunkPos.REGION_SIZE;

    /** Requests that may pass a chunk that waits to be written, so that a busy file is written as well. */
    private static final int MAX_REQUESTS_PER_WRITE = 16;

    /** How long the search for old chunks keeps others from the file. At least one chunk is read each time. */
    private static final long SEARCH_SLICE_NANOS = 2_000_000;

    /** In {@link #admitted}, for good. */
    private static final int RETIRED = -1;

    /** What it throws goes to who asked. */
    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }

    /**
     * @param ready what the action needs. Until then it and all later requests wait, without a slot
     * @param done  completed by the action, or with what it throws
     */
    private record Request(CompletableFuture<?> ready, CompletableFuture<?> done, Action action) {
    }

    /** A chunk that differs from the file. */
    private static final class PendingWrite {
        /** Null to delete the chunk. Nobody changes it: readers get copies. */
        private @Nullable CompoundTag data;

        /** Once the newest data is in the file, or could not be written. */
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        /** Why it is in {@link RegionQueue#unwritten}, or null. */
        private final @Nullable Throwable failure;

        private PendingWrite(@Nullable CompoundTag data, @Nullable Throwable failure) {
            this.data = data;
            this.failure = failure;
        }
    }

    private static final CompletableFuture<?> READY = CompletableFuture.completedFuture(null);

    private final ChunkFiles files;
    private final DiskSlots slots;
    private final int regionX;
    private final int regionZ;

    private final Queue<Request> requests = new ConcurrentLinkedQueue<>();

    /**
     * How many requests are in the queue or about to be added to it, or {@link #RETIRED}. Who counts up is sure that
     * the request will be run, and who runs it can only retire it at 0.
     */
    private final AtomicInteger admitted = new AtomicInteger();

    /** Whether it waits for a slot, has one, or waits for what the next request needs. Stays set when it retires. */
    private final AtomicBoolean scheduled = new AtomicBoolean();

    /** Whether there was nothing to write, flush or report when it was last run. */
    private volatile boolean settled = true;

    /** Whether it was run since {@link #forgetUse}. */
    private volatile boolean used;

    /** The rest belongs to who runs it. Both maps are by packed chunk position, and no chunk is in both. */
    private final Long2ObjectLinkedOpenHashMap<PendingWrite> pending = new Long2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectLinkedOpenHashMap<PendingWrite> unwritten = new Long2ObjectLinkedOpenHashMap<>();

    /** Null until it is needed. */
    private @Nullable RegionAccess file;

    /** What nobody has heard of who counts on a save: data that is lost or may not have reached the device. */
    private @Nullable Throwable unreported;
    private int requestsSinceWrite;
    private boolean ended;

    RegionQueue(ChunkFiles files, DiskSlots slots, int regionX, int regionZ) {
        this.files = files;
        this.slots = slots;
        this.regionX = regionX;
        this.regionZ = regionZ;
    }

    /**
     * @param encoded the chunk's data, or null in it to delete the chunk
     * @return done once this or newer data is in the file. Null if this has retired
     */
    @Nullable CompletableFuture<Void> store(ChunkPos pos, CompletableFuture<@Nullable CompoundTag> encoded) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        Request request = new Request(encoded, done, () -> this.accept(pos.pack(), encoded.join(), done));
        return this.ask(request) ? done : null;
    }

    /** What is in it belongs to the caller. Returns null if this has retired. */
    @Nullable CompletableFuture<Optional<CompoundTag>> read(ChunkPos pos) {
        CompletableFuture<Optional<CompoundTag>> done = new CompletableFuture<>();
        Request request = new Request(READY, done, () -> {
            PendingWrite write = this.notInFile(pos);
            if (write == null) {
                done.complete(Optional.ofNullable(this.file().read(pos)));
            } else {
                done.complete(Optional.ofNullable(write.data).map(CompoundTag::copy));
            }
        });
        return this.ask(request) ? done : null;
    }

    /** Returns null if this has retired. */
    @Nullable CompletableFuture<Void> scan(ChunkPos pos, StreamTagVisitor visitor) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        Request request = new Request(READY, done, () -> {
            this.scanNow(pos, visitor);
            done.complete(null);
        });
        return this.ask(request) ? done : null;
    }

    /**
     * Looks through the whole region, in slices between which others get at the file.
     *
     * @param isOld gets a chunk's {@code DataVersion} and {@code blending_data}
     * @return the indices {@code z * 32 + x} within the region. A chunk that can't be read isn't among them. Null if
     *         this has retired
     */
    @Nullable CompletableFuture<BitSet> findOldChunks(Predicate<CompoundTag> isOld) {
        CompletableFuture<BitSet> done = new CompletableFuture<>();
        Request request = new Request(READY, done, () -> this.searchSlice(0, new BitSet(CHUNKS), isOld, done));
        return this.ask(request) ? done : null;
    }

    /**
     * Done once all that was stored before is in the file, and fails if some of it isn't. If this has retired, that is
     * so already: closing the file flushed it.
     *
     * @param flush whether the device has to have it, too
     */
    CompletableFuture<Void> synchronize(boolean flush) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        boolean isAdmitted = this.ask(new Request(READY, done, () -> {
            this.retryUnwritten();
            CompletableFuture<?>[] writes = this.pending.values().stream().map(write -> write.done)
                    .toArray(CompletableFuture<?>[]::new);
            // Runs here or in the last of these writes, and this can't retire before either has returned.
            CompletableFuture.allOf(writes).whenComplete((_, failure) ->
                    this.enqueue(new Request(READY, done, () -> this.endSynchronize(flush, failure, done))));
        }));
        if (!isAdmitted) {
            done.complete(null);
        }
        return done;
    }

    /** Closes the file until it is needed again. If nothing else is left to do, this retires. */
    void release() {
        this.ask(new Request(READY, new CompletableFuture<>(), () -> {
            RegionAccess released = this.file;
            this.file = null;
            this.closeFile(released);
        }));
    }

    /** Writes everything that was stored before, and closes the file for good. Later requests fail. */
    CompletableFuture<Void> close() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        if (!this.enqueue(new Request(READY, done, () -> this.end(done)))) {
            done.complete(null);
        }
        return done;
    }

    /** Whether {@link #synchronize} would have nothing to do for what the caller stored. */
    boolean isSettled() {
        // In this order: a request leaves the queue while this is scheduled, and that ends after settled is known.
        return this.requests.isEmpty() && !this.scheduled.get() && this.settled;
    }

    /** Returns whether it was run since the last call. */
    boolean forgetUse() {
        boolean wasUsed = this.used;
        this.used = false;
        return wasUsed;
    }

    /** Returns false if this has retired. Otherwise the request is or will be done, or has failed. */
    private boolean ask(Request request) {
        // Who sees this false before close() sets it is in time: the region is in the map that close() goes through,
        // or has retired.
        if (this.files.isClosed()) {
            request.done.completeExceptionally(this.files.closedFailure());
            return true;
        }
        return this.enqueue(request);
    }

    /** Returns false if this has retired, which it can't have for who runs it. */
    private boolean enqueue(Request request) {
        if (this.admitted.getAndUpdate(count -> count == RETIRED ? RETIRED : count + 1) == RETIRED) {
            return false;
        }
        this.requests.add(request);
        this.schedule();
        return true;
    }

    private void schedule() {
        if (!this.scheduled.get() && this.scheduled.compareAndSet(false, true)) {
            this.slots.submit(this);
        }
    }

    /** Runs one operation in a slot. Returns whether it needs another slot. */
    boolean runNext() {
        this.used = true;
        Request next = this.requests.peek();
        boolean isReady = next != null && next.ready.isDone();
        if (!this.pending.isEmpty() && (!isReady || this.requestsSinceWrite >= MAX_REQUESTS_PER_WRITE)) {
            this.writeNext();
        } else if (isReady) {
            this.requests.remove();
            this.admitted.decrementAndGet();
            this.requestsSinceWrite++;
            this.answer(next);
        } else if (next != null) {
            // Still scheduled, so nobody else runs it meanwhile.
            next.ready.whenComplete((_, _) -> this.slots.submit(this));
            return false;
        }

        this.settled = this.file == null && this.pending.isEmpty() && this.unwritten.isEmpty()
                && this.unreported == null;
        if (!this.requests.isEmpty() || !this.pending.isEmpty()) {
            return true;
        }

        // If it fails, a request is on its way, and this is run again for it.
        if (this.settled && this.admitted.compareAndSet(0, RETIRED)) {
            this.files.forget(this.regionX, this.regionZ, this);
            return false;
        }

        this.scheduled.set(false);
        // One that came before that has left the scheduling to this.
        if (!this.requests.isEmpty()) {
            this.schedule();
        }
        return false;
    }

    private void answer(Request request) {
        if (this.ended) {
            request.done.completeExceptionally(this.files.closedFailure());
            return;
        }

        try {
            request.action.run();
        } catch (Throwable t) {
            // A failed encoder left no pending write for the next save or close to discover.
            if (request.ready.isCompletedExceptionally()) {
                this.noteUnreported(t);
            }
            request.done.completeExceptionally(t);
        }
    }

    private void accept(long pos, @Nullable CompoundTag data, CompletableFuture<Void> done) {
        if (this.unwritten.remove(pos) != null) {
            this.files.forgetUnwritten(1);
        }

        PendingWrite write = this.pending.get(pos);
        if (write == null) {
            write = new PendingWrite(data, null);
            this.pending.put(pos, write);
        } else {
            write.data = data;
        }
        write.done.whenComplete((_, failure) -> complete(done, failure));
    }

    private void writeNext() {
        this.requestsSinceWrite = 0;
        long key = this.pending.firstLongKey();
        PendingWrite write = this.pending.removeFirst();
        ChunkPos pos = ChunkPos.unpack(key);
        try {
            this.file().write(pos, write.data);
        } catch (Throwable t) {
            this.reopen();
            this.keepUnwritten(pos, write.data, t);
            write.done.completeExceptionally(t);
            return;
        }

        // The disk works again.
        this.retryUnwritten();
        write.done.complete(null);
    }

    private void keepUnwritten(ChunkPos pos, @Nullable CompoundTag data, Throwable failure) {
        if (this.files.tryKeepUnwritten()) {
            this.unwritten.put(pos.pack(), new PendingWrite(data, failure));
            LOGGER.error("Chunk {} could not be written to {}. It is kept in memory, and the next flushed save tries "
                    + "again", pos, this, failure);
        } else {
            this.noteUnreported(failure);
            LOGGER.error("Chunk {} could not be written to {}, and its changes are lost: too many others are kept in "
                    + "memory already", pos, this, failure);
        }
    }

    private void retryUnwritten() {
        if (!this.unwritten.isEmpty()) {
            this.files.forgetUnwritten(this.unwritten.size());
            this.pending.putAll(this.unwritten);
            this.unwritten.clear();
        }
    }

    private @Nullable PendingWrite notInFile(ChunkPos pos) {
        long key = pos.pack();
        PendingWrite write = this.pending.get(key);
        return write != null ? write : this.unwritten.get(key);
    }

    private void scanNow(ChunkPos pos, StreamTagVisitor visitor) throws IOException {
        PendingWrite write = this.notInFile(pos);
        if (write == null) {
            this.file().scan(pos, visitor);
        } else if (write.data != null) {
            write.data.acceptAsRoot(visitor);
        }
    }

    private void searchSlice(int firstIndex, BitSet old, Predicate<CompoundTag> isOld,
            CompletableFuture<BitSet> done) {
        ChunkPos first = ChunkPos.minFromRegion(this.regionX, this.regionZ);
        long start = System.nanoTime();
        int index = firstIndex;
        do {
            ChunkPos pos = new ChunkPos(first.x() + index % ChunkPos.REGION_SIZE,
                    first.z() + index / ChunkPos.REGION_SIZE);
            CollectFields fields = new CollectFields(new FieldSelector(IntTag.TYPE, "DataVersion"),
                    new FieldSelector(CompoundTag.TYPE, "blending_data"));
            try {
                this.scanNow(pos, fields);
                if (fields.getResult() instanceof CompoundTag chunk && isOld.test(chunk)) {
                    old.set(index);
                }
            } catch (Exception e) {
                // As in Minecraft, one that is damaged doesn't keep others from being generated.
                LOGGER.warn("Chunk {} in {} could not be searched for old terrain", pos, this, e);
            }
            index++;
        } while (index < CHUNKS && System.nanoTime() - start < SEARCH_SLICE_NANOS);

        if (index == CHUNKS) {
            done.complete(old);
            return;
        }
        int next = index;
        this.enqueue(new Request(READY, done, () -> this.searchSlice(next, old, isOld, done)));
    }

    /** @param writeFailure of a write that it waited for, or null */
    private void endSynchronize(boolean flush, @Nullable Throwable writeFailure, CompletableFuture<Void> done) {
        // Also after a failed write, for the sake of the others.
        if (flush && this.file != null) {
            try {
                this.file.flush();
            } catch (Throwable t) {
                LOGGER.error("{} could not be flushed. Its newest chunks may be lost if the machine fails", this, t);
                this.noteUnreported(t);
            }
        }

        Throwable failure = both(writeFailure, this.unreported);
        this.unreported = null;
        complete(done, failure);
    }

    /** In one go, because nobody may write to the file once the storage is closed. */
    private void end(CompletableFuture<Void> done) {
        this.retryUnwritten();
        while (!this.pending.isEmpty()) {
            this.writeNext();
        }

        RegionAccess last = this.file;
        this.file = null;
        this.closeFile(last);

        for (PendingWrite write : this.unwritten.values()) {
            this.noteUnreported(write.failure);
        }
        this.files.forgetUnwritten(this.unwritten.size());
        this.unwritten.clear();
        this.ended = true;
        Throwable failure = this.unreported;
        this.unreported = null;
        complete(done, failure);
    }

    private RegionAccess file() {
        RegionAccess current = this.file;
        if (current == null) {
            current = this.files.open();
            this.file = current;
            this.files.noteOpen(this);
        }
        return current;
    }

    /**
     * After a write that failed halfway, the file object can take a chunk for written or deleted whose header never
     * reached the disk. What reads the header anew can't.
     */
    private void reopen() {
        RegionAccess failed = this.file;
        if (failed != null) {
            this.file = this.files.open();
            this.closeFile(failed);
        }
    }

    private void closeFile(@Nullable RegionAccess closing) {
        if (closing == null) {
            return;
        }

        try {
            closing.close();
        } catch (Throwable t) {
            LOGGER.error("{} could not be closed properly. Its newest chunks may be lost if the machine fails", this,
                    t);
            this.noteUnreported(t);
        }
    }

    private void noteUnreported(@Nullable Throwable failure) {
        this.unreported = both(this.unreported, failure);
    }

    private static @Nullable Throwable both(@Nullable Throwable first, @Nullable Throwable second) {
        if (first == null) {
            return second;
        }
        if (second != null && second != first) {
            first.addSuppressed(second);
        }
        return first;
    }

    private static void complete(CompletableFuture<Void> done, @Nullable Throwable failure) {
        if (failure == null) {
            done.complete(null);
        } else {
            done.completeExceptionally(failure);
        }
    }

    @Override
    public String toString() {
        return "r." + this.regionX + "." + this.regionZ + ".mca in " + this.files;
    }
}
