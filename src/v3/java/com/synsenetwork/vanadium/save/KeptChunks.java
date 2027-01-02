package com.synsenetwork.vanadium.save;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.nbt.CompoundTag;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The chunks of a level that have to stay in memory because their copy for the disk failed or is not encoded yet, and
 * when to try each again. It also counts those that had to go nevertheless. That count belongs to no position, so the
 * chunk that is loaded in such a place next can't make up for what was lost there.
 *
 * <p>Chunks are packed positions, and times are of {@code Util.getMillis}. Knows nothing of the live world, so that it
 * can be tested without it. The level's {@code ChunkMap} owns it. Server thread, except for the end of an
 * {@link Encoding}.
 */
public final class KeptChunks {
    /**
     * From a failed copy to the next one, unless a save of all chunks comes first. Each failure logs an error. Chosen,
     * not measured.
     */
    public static final long RETRY_MILLIS = TimeUnit.MINUTES.toMillis(1);

    /**
     * Chunks that are kept after a failure. With more of them the server has to stop, and none is dropped for it. As
     * many as the region files keep after failed writes. Chosen, not measured.
     */
    public static final int MAX_KEPT = 512;

    /**
     * After so many encoded copies a chunk that leaves doesn't wait for the next one. One that changes again each time,
     * such as from being copied, would never leave otherwise. Chosen, not measured.
     */
    static final int MAX_ENCODED = 3;

    /** What becomes of one copy. Ends once, and whatever it is told after that changes nothing. */
    public static final class Encoding {
        private final long chunk;
        private final Queue<Encoding> ended;
        private final AtomicBoolean hasEnded = new AtomicBoolean();

        /** Written before this is in the queue, and read after. */
        private boolean hasFailed;

        /** Whether the chunk is gone, so that nobody can copy it again. Server thread. */
        private boolean hasLeft;

        private Encoding(long chunk, Queue<Encoding> ended) {
            this.chunk = chunk;
            this.ended = ended;
        }

        /**
         * Runs the encoder here and takes note of how it ends. That is known before the storage hears of it, so a save
         * that fails for it is followed by one that tries again. Any thread.
         */
        public CompoundTag encode(Supplier<CompoundTag> encoder) {
            try {
                CompoundTag encoded = encoder.get();
                this.succeed();
                return encoded;
            } catch (Throwable t) {
                this.fail();
                throw t;
            }
        }

        /** The storage gets the data now, and keeps it until it is written. Any thread. */
        void succeed() {
            this.end(false);
        }

        /** Also for a copy that nobody encodes, because the storage doesn't take it. Any thread. */
        public void fail() {
            this.end(true);
        }

        private void end(boolean failed) {
            if (this.hasEnded.compareAndSet(false, true)) {
                this.hasFailed = failed;
                this.ended.add(this);
            }
        }

        public long chunk() {
            return this.chunk;
        }

        public boolean hasLeft() {
            return this.hasLeft;
        }
    }

    /** When to try each again, the next one first. */
    private final Long2LongLinkedOpenHashMap retryMillis = new Long2LongLinkedOpenHashMap();

    /** The newest of each chunk in memory. What becomes of an older copy no longer matters. */
    private final Long2ObjectOpenHashMap<Encoding> encodings = new Long2ObjectOpenHashMap<>();
    private final Queue<Encoding> ended = new ConcurrentLinkedQueue<>();

    /** Those that leave once their newest copy is encoded. */
    private final LongSet waiting = new LongOpenHashSet();

    /** How many copies of each were encoded while it waited, since its last failure. */
    private final Long2IntOpenHashMap encodedCopies = new Long2IntOpenHashMap();

    /** Those whose newest copy is encoded, so that they can leave now. */
    private final LongLinkedOpenHashSet ready = new LongLinkedOpenHashSet();

    /** Since {@link #takeLost}. */
    private int lost;

    /** For a copy that is about to be encoded. Its end must be told. */
    public Encoding beginEncoding(long chunk) {
        Encoding encoding = new Encoding(chunk, this.ended);
        this.encodings.put(chunk, encoding);
        return encoding;
    }

    /**
     * Returns whether a chunk that could leave has to wait for its newest copy. If so, it is due once that is encoded.
     */
    public boolean awaitEncoding(long chunk) {
        if (!this.encodings.containsKey(chunk) || this.encodedCopies.get(chunk) >= MAX_ENCODED) {
            return false;
        }
        this.waiting.add(chunk);
        return true;
    }

    /**
     * Takes note of the copies that have been encoded, up to the next one that could not be and that matters: the
     * newest of a chunk, or one whose chunk has left.
     *
     * @return null if there is no other
     */
    public @Nullable Encoding pollFailed() {
        Encoding encoding;
        while ((encoding = this.ended.poll()) != null) {
            if (encoding.hasLeft) {
                if (encoding.hasFailed) {
                    return encoding;
                }
                continue;
            }

            long chunk = encoding.chunk;
            if (!this.encodings.remove(chunk, encoding)) {
                continue;
            }
            boolean hasWaited = this.waiting.remove(chunk);
            if (encoding.hasFailed) {
                this.encodedCopies.remove(chunk);
                return encoding;
            }

            if (hasWaited) {
                this.encodedCopies.addTo(chunk, 1);
            }
            if (hasWaited || this.retryMillis.containsKey(chunk)) {
                this.retryMillis.remove(chunk);
                this.ready.add(chunk);
            }
        }
        return null;
    }

    /** After a failure of a chunk that is out of the world. */
    public void keep(long chunk, long nowMillis) {
        this.retryMillis.putAndMoveToLast(chunk, nowMillis + RETRY_MILLIS);
    }

    /** Whether the chunk is here because of a failure, and no copy has been encoded since. */
    public boolean isKept(long chunk) {
        return this.retryMillis.containsKey(chunk);
    }

    public boolean hasTooMany() {
        return this.retryMillis.size() > MAX_KEPT;
    }

    /**
     * The chunks to try now. Those that have failed stay kept until they leave, and have their next turn like after a
     * failure.
     */
    public LongList takeDue(long nowMillis) {
        LongList due = this.takeReady();
        while (!this.retryMillis.isEmpty() && this.retryMillis.get(this.retryMillis.firstLongKey()) <= nowMillis) {
            long chunk = this.retryMillis.firstLongKey();
            due.add(chunk);
            this.retryMillis.putAndMoveToLast(chunk, nowMillis + RETRY_MILLIS);
        }
        return due;
    }

    /** As {@link #takeDue}, but all that have failed, for a server that stops. */
    public LongList takeAll() {
        LongList due = this.takeReady();
        due.addAll(this.retryMillis.keySet());
        return due;
    }

    private LongList takeReady() {
        LongList taken = new LongArrayList(this.ready);
        this.ready.clear();
        return taken;
    }

    /** The chunk is back in the world. What becomes of its newest copy still matters. */
    public void release(long chunk) {
        this.retryMillis.remove(chunk);
        this.waiting.remove(chunk);
        this.encodedCopies.remove(chunk);
        this.ready.remove(chunk);
    }

    /** The chunk has left the memory. If its newest copy can't be encoded, that is a loss. */
    public void noteLeft(long chunk) {
        this.release(chunk);
        Encoding newest = this.encodings.remove(chunk);
        if (newest != null) {
            newest.hasLeft = true;
        }
    }

    /** A chunk has left the memory without its changes. */
    public void noteLost() {
        this.lost++;
    }

    /** How many were lost since the last call, for who reports it. */
    public int takeLost() {
        int reported = this.lost;
        this.lost = 0;
        return reported;
    }
}
