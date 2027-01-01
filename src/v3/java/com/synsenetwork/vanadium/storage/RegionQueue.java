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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * All that is asked of one region file, and the chunks that still have to be written to it. What is asked of a chunk
 * is done in the order in which it was asked. A store whose encoder hasn't ended only holds what comes after it for the
 * same chunk, and a save, a search or a close that has to see its data. The file belongs to whoever runs
 * {@link #runNext}, which {@link DiskSlots} never does twice at a time.
 *
 * <p>Once a store's data is here it is available to later requests. Its future completes after the write. The next
 * store replaces data that hasn't been written yet, and whoever reads it gets the newest. Data that couldn't be
 * written stays readable, too, and none is dropped before the storage closes. It is tried again after a delay, when a
 * save is flushed, when the storage closes and, once per delay, when another write to the file succeeds.
 *
 * <p>Answering a request from memory should not cost a round of slow writes to the other files. A turn answers
 * several such requests, but gives up the slot after a slow one.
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

    /** Requests that are answered in one slot, however cheap they are. Chosen, not measured. */
    private static final int MAX_REQUESTS_PER_SLICE = 64;

    /**
     * After this long, a slice of requests begins no other one, and the search for old chunks reads no other chunk. At
     * least one is done each time.
     */
    private static final long SLICE_NANOS = 2_000_000;

    /** Slices that may pass a chunk that waits to be written, so that a busy file is written as well. */
    private static final int MAX_SLICES_PER_WRITE = 16;

    /** In {@link #admitted}, for good. */
    private static final int RETIRED = -1;

    /** What it throws goes to who asked. */
    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }

    /**
     * @param chunk whose earlier requests have to be done first, or null for the file as a whole
     * @param ready what the action needs. Until then it and all later requests for the chunk wait, without a slot
     * @param done  completed by the action, or with what it throws
     */
    private record Request(@Nullable ChunkPos chunk, CompletableFuture<?> ready, CompletableFuture<?> done,
            Action action) {
        /** For the file as a whole. */
        private Request(CompletableFuture<?> done, Action action) {
            this(null, READY, done, action);
        }

        /** Only a store brings data of its own, even if that is there already. */
        private boolean isStore() {
            return this.ready != READY;
        }
    }

    /** One search of the whole region for old chunks. */
    private static final class Search {
        private final Predicate<CompoundTag> isOld;
        private final CompletableFuture<BitSet> done;

        /** By index within the region, as all here. */
        private final BitSet old = new BitSet(CHUNKS);

        /** Those with an unfinished store from before the search. They are searched right after it. */
        private final BitSet held = new BitSet(CHUNKS);

        /** Chunks that haven't been searched. */
        private int left = CHUNKS;

        private Search(Predicate<CompoundTag> isOld, CompletableFuture<BitSet> done) {
            this.isOld = isOld;
            this.done = done;
        }
    }

    /** A chunk that differs from the file. */
    private static final class PendingWrite {
        /** Null to delete the chunk. Nobody changes it: readers get copies. */
        private @Nullable CompoundTag data;

        /** Once the newest data is in the file, or could not be written. */
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        /**
         * Why the chunk's last write failed, or null if it didn't. It counts for {@link ChunkFiles#noteUnwritten} until
         * this or newer data is in the file, also while it is tried again.
         */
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

    /** Whether it waits for a slot or has one. Stays set when it retires. */
    private final AtomicBoolean scheduled = new AtomicBoolean();

    /** Whether there was nothing to wait for, write, flush or report when it was last run. */
    private volatile boolean settled = true;

    /** Whether it was run since {@link #forgetUse}. */
    private volatile boolean used;

    /** The rest belongs to who runs it. The maps are by packed chunk position, and no chunk is in both of these. */
    private final Long2ObjectLinkedOpenHashMap<PendingWrite> pending = new Long2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectLinkedOpenHashMap<PendingWrite> unwritten = new Long2ObjectLinkedOpenHashMap<>();

    /**
     * What waits for an encoder: first a store, then all that was asked of the chunk since. None is empty. Once the
     * first request is ready, another one in {@link #requests} runs it.
     */
    private final Long2ObjectLinkedOpenHashMap<ArrayDeque<Request>> held = new Long2ObjectLinkedOpenHashMap<>();

    /** Null until it is needed. */
    private @Nullable RegionAccess file;

    /** What nobody has heard of who counts on a save: data that is lost or may not have reached the device. */
    private @Nullable Throwable unreported;

    /** Slices that have passed the chunks in {@link #pending} since the last write. 0 if there are none. */
    private int slicesSinceWrite;

    /** Whether {@link ChunkFiles#retryLater} still has to call. */
    private boolean retryScheduled;

    /** Whether a write that succeeded has brought the failed ones along since the last delay. */
    private boolean retriedEarly;

    /** Of a {@link #close} that waits until nothing is held, or null. */
    private @Nullable CompletableFuture<Void> closing;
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
        Request request = new Request(pos, encoded, done, () -> this.accept(pos.pack(), encoded.join(), done));
        return this.ask(request) ? done : null;
    }

    /** What is in it belongs to the caller. Returns null if this has retired. */
    @Nullable CompletableFuture<Optional<CompoundTag>> read(ChunkPos pos) {
        CompletableFuture<Optional<CompoundTag>> done = new CompletableFuture<>();
        Request request = new Request(pos, READY, done, () -> {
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
        Request request = new Request(pos, READY, done, () -> {
            this.scanNow(pos, visitor);
            done.complete(null);
        });
        return this.ask(request) ? done : null;
    }

    /**
     * Looks through the whole region, in slices between which others get at the file. Waits for the encoders of chunks
     * that were stored before, and not for later ones.
     *
     * @param isOld gets a chunk's {@code DataVersion} and {@code blending_data}
     * @return the indices {@code z * 32 + x} within the region. A chunk that can't be read isn't among them. Null if
     *         this has retired
     */
    @Nullable CompletableFuture<BitSet> findOldChunks(Predicate<CompoundTag> isOld) {
        CompletableFuture<BitSet> done = new CompletableFuture<>();
        Request request = new Request(done, () -> this.beginSearch(new Search(isOld, done)));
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
        boolean isAdmitted = this.ask(new Request(done, () -> {
            this.retryUnwritten();
            // Runs here, or where the last of them is written or fails, and this can't retire before either returns.
            CompletableFuture.allOf(this.unfinishedStores()).whenComplete((_, failure) ->
                    this.enqueue(new Request(done, () -> this.endSynchronize(flush, failure, done))));
        }));
        if (!isAdmitted) {
            done.complete(null);
        }
        return done;
    }

    /** Closes the file until it is needed again. If nothing else is left to do, this retires. */
    void release() {
        this.ask(new Request(new CompletableFuture<>(), () -> {
            RegionAccess released = this.file;
            this.file = null;
            this.closeFile(released);
        }));
    }

    /**
     * Writes everything that was stored before, once it is encoded, and closes the file for good. Later requests fail.
     */
    CompletableFuture<Void> close() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        if (!this.enqueue(new Request(done, () -> this.end(done)))) {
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

    /** Writes one chunk or answers a slice of requests in a slot. Returns whether it needs another slot. */
    boolean runNext() {
        this.used = true;
        Request next = this.requests.peek();
        if (!this.pending.isEmpty() && (next == null || this.slicesSinceWrite >= MAX_SLICES_PER_WRITE)) {
            this.writeNext();
        } else if (next != null) {
            this.answerSlice(next);
        }

        this.settled = this.file == null && this.held.isEmpty() && this.pending.isEmpty()
                && this.unwritten.isEmpty() && this.unreported == null;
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

    /** @param first in {@link #requests}, which has those that follow */
    private void answerSlice(Request first) {
        if (!this.pending.isEmpty()) {
            this.slicesSinceWrite++;
        }

        long start = this.slots.nanoTime();
        int answered = 0;
        Request next = first;
        do {
            this.requests.remove();
            this.admitted.decrementAndGet();
            this.answerInOrder(next);
            answered++;
            next = this.requests.peek();
        } while (next != null && answered < MAX_REQUESTS_PER_SLICE && this.slots.nanoTime() - start < SLICE_NANOS);
    }

    /** Answers it now, or puts it behind what its chunk waits for. */
    private void answerInOrder(Request request) {
        ChunkPos pos = request.chunk;
        // Nothing is held any more once this has ended.
        if (pos == null || this.ended) {
            this.answer(request);
            return;
        }

        ArrayDeque<Request> line = this.held.get(pos.pack());
        if (line != null) {
            line.add(request);
        } else if (request.ready.isDone()) {
            this.answer(request);
        } else {
            line = new ArrayDeque<>();
            line.add(request);
            this.held.put(pos.pack(), line);
            this.resumeWhenReady(pos, request);
        }
    }

    /** @param first of those that are held for the chunk */
    private void resumeWhenReady(ChunkPos pos, Request first) {
        // This can't have retired by then, because it doesn't while anything is held.
        first.ready.whenComplete((_, _) ->
                this.enqueue(new Request(new CompletableFuture<>(), () -> this.answerHeld(pos))));
    }

    /** Only the first one, so that a long line doesn't keep others from the file. */
    private void answerHeld(ChunkPos pos) {
        ArrayDeque<Request> line = this.held.get(pos.pack());
        this.answer(line.remove());

        Request next = line.peek();
        if (next != null) {
            this.resumeWhenReady(pos, next);
            return;
        }

        this.held.remove(pos.pack());
        CompletableFuture<Void> waiting = this.closing;
        if (waiting != null && this.held.isEmpty()) {
            this.closing = null;
            this.enqueue(new Request(waiting, () -> this.end(waiting)));
        }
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
        PendingWrite write = this.pending.get(pos);
        if (write == null) {
            PendingWrite failed = this.unwritten.remove(pos);
            write = new PendingWrite(data, failed == null ? null : failed.failure);
            this.pending.put(pos, write);
        } else {
            write.data = data;
        }
        write.done.whenComplete((_, failure) -> complete(done, failure));
    }

    /** Each is done once its data or newer data is in the file, and fails if it can't be encoded or written. */
    private CompletableFuture<?>[] unfinishedStores() {
        List<CompletableFuture<?>> stores = new ArrayList<>();
        for (PendingWrite write : this.pending.values()) {
            stores.add(write.done);
        }
        for (ArrayDeque<Request> line : this.held.values()) {
            for (Request request : line) {
                if (request.isStore()) {
                    stores.add(request.done);
                }
            }
        }
        return stores.toArray(CompletableFuture<?>[]::new);
    }

    private void writeNext() {
        this.slicesSinceWrite = 0;
        long key = this.pending.firstLongKey();
        PendingWrite write = this.pending.removeFirst();
        ChunkPos pos = ChunkPos.unpack(key);
        try {
            this.file().write(pos, write.data);
        } catch (Throwable t) {
            this.keepUnwritten(pos, write, t);
            this.reopen();
            write.done.completeExceptionally(t);
            return;
        }

        if (write.failure != null) {
            this.files.forgetUnwritten(1);
        }
        if (!this.unwritten.isEmpty() && !this.retriedEarly) {
            // The disk may work again. If it only does for some chunks, the others must not fail after each of them.
            this.retriedEarly = true;
            this.retryUnwritten();
        }
        write.done.complete(null);
    }

    private void keepUnwritten(ChunkPos pos, PendingWrite failed, Throwable failure) {
        this.unwritten.put(pos.pack(), new PendingWrite(failed.data, failure));
        LOGGER.error("Chunk {} could not be written to {}. It is kept in memory and tried again", pos, this, failure);

        if (!this.retryScheduled && !this.files.isClosed()) {
            this.retryScheduled = true;
            this.files.retryLater(this::retryAfterDelay);
        }
        if (failed.failure == null) {
            this.files.noteUnwritten();
        }
    }

    /** Any thread. Does nothing if this has retired, which it only does without failed writes. */
    private void retryAfterDelay() {
        this.ask(new Request(new CompletableFuture<>(), () -> {
            this.retryScheduled = false;
            this.retriedEarly = false;
            this.retryUnwritten();
        }));
    }

    private void retryUnwritten() {
        this.pending.putAll(this.unwritten);
        this.unwritten.clear();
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

    private void beginSearch(Search search) {
        for (long key : this.held.keySet()) {
            ChunkPos pos = ChunkPos.unpack(key);
            int index = pos.getRegionLocalZ() * ChunkPos.REGION_SIZE + pos.getRegionLocalX();
            search.held.set(index);
            this.held.get(key).add(new Request(pos, READY, search.done, () -> this.searchChunk(search, index)));
        }
        this.searchSlice(search, 0);
    }

    private void searchSlice(Search search, int firstIndex) {
        long start = this.slots.nanoTime();
        int index = search.held.nextClearBit(firstIndex);
        while (index < CHUNKS) {
            this.searchChunk(search, index);
            index = search.held.nextClearBit(index + 1);
            if (this.slots.nanoTime() - start >= SLICE_NANOS) {
                break;
            }
        }

        if (index < CHUNKS) {
            int next = index;
            this.enqueue(new Request(search.done, () -> this.searchSlice(search, next)));
        }
    }

    private void searchChunk(Search search, int index) {
        ChunkPos first = ChunkPos.minFromRegion(this.regionX, this.regionZ);
        ChunkPos pos = new ChunkPos(first.x() + index % ChunkPos.REGION_SIZE,
                first.z() + index / ChunkPos.REGION_SIZE);
        CollectFields fields = new CollectFields(new FieldSelector(IntTag.TYPE, "DataVersion"),
                new FieldSelector(CompoundTag.TYPE, "blending_data"));
        try {
            this.scanNow(pos, fields);
            if (fields.getResult() instanceof CompoundTag chunk && search.isOld.test(chunk)) {
                search.old.set(index);
            }
        } catch (Exception e) {
            // As in Minecraft, one that is damaged doesn't keep others from being generated.
            LOGGER.warn("Chunk {} in {} could not be searched for old terrain", pos, this, e);
        }

        search.left--;
        if (search.left == 0) {
            search.done.complete(search.old);
        }
    }

    /** @param writeFailure of a store that it waited for, or null */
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

    /**
     * Waits until nothing is held. Does the rest in one go, because nobody may write to the file once the storage is
     * closed.
     */
    private void end(CompletableFuture<Void> done) {
        if (!this.held.isEmpty()) {
            this.closing = done;
            return;
        }

        this.retryUnwritten();
        while (!this.pending.isEmpty()) {
            this.writeNext();
        }

        RegionAccess last = this.file;
        this.file = null;
        this.closeFile(last);

        if (!this.unwritten.isEmpty()) {
            LOGGER.error("{} is closed without the last changes of {} chunks, which could not be written and are lost",
                    this, this.unwritten.size());
            for (PendingWrite write : this.unwritten.values()) {
                this.noteUnreported(write.failure);
            }
            this.files.forgetUnwritten(this.unwritten.size());
            this.unwritten.clear();
        }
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
