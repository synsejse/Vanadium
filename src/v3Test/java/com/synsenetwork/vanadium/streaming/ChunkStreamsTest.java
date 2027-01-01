package com.synsenetwork.vanadium.streaming;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnPool;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Chunks of a single byte on two workers. The test's thread is the host. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class ChunkStreamsTest {
    private static final int WORKERS = 2;

    /** A chunk whose content is its revision. */
    private static final class TestChunk extends ChunkStream {
        private byte revision;

        /** Of the latest copy. */
        private byte copied;

        private TestChunk(long position) {
            super(position);
        }

        @Override
        RecordedSections capture() {
            this.copied = this.revision;
            return new RecordedSections(new byte[] {this.revision}, new int[0], new long[0][]);
        }

        @Override
        boolean isCurrent() {
            return this.copied == this.revision;
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, 1024, 1, (_, thrown) -> this.failure.set(thrown));
    private final ChunkStreams streams = new ChunkStreams(this.pool);

    /** Lets a turn go that a test holds. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.streams.close();
        this.pool.close();
        assertNull(this.failure.get(), "a turn failed");
    }

    /** One player's batch. */
    private List<TestChunk> send(int limit, List<TestChunk> nearestFirst) {
        ChunkStreams.NextBatch batch = this.streams.nextBatch(limit);
        List<TestChunk> chosen = new ArrayList<>();
        for (TestChunk chunk : nearestFirst) {
            if (!batch.isFull() && batch.offer(chunk)) {
                chosen.add(chunk);
            }
        }
        return chosen;
    }

    private static void awaitEncoded(TestChunk... chunks) {
        for (TestChunk chunk : chunks) {
            Threads.await(() -> chunk.encoded() != null, "a chunk was not encoded");
        }
    }

    private static List<TestChunk> chunks(int count) {
        List<TestChunk> chunks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            chunks.add(new TestChunk(i));
        }
        return chunks;
    }

    /** Holds the turns of the chunk at position 0 and returns once the first has begun. */
    private CountDownLatch holdFirst() {
        CountDownLatch held = new CountDownLatch(1);
        this.streams.setGate(chunk -> {
            if (chunk == 0) {
                held.countDown();
                Threads.await(this.release);
            }
        });
        return held;
    }

    @Test
    void playersShareOneCopy() {
        CountDownLatch held = this.holdFirst();
        TestChunk chunk = new TestChunk(0);
        assertEquals(List.of(), this.send(1, List.of(chunk)));
        Threads.await(held);
        assertEquals(List.of(), this.send(1, List.of(chunk)));
        this.release.countDown();
        awaitEncoded(chunk);

        byte[] encoded = chunk.encoded();
        assertEquals(List.of(chunk), this.send(1, List.of(chunk)));
        assertEquals(List.of(chunk), this.send(1, List.of(chunk)));
        assertSame(encoded, chunk.encoded());
        assertEquals(new StreamingProgress(1, 2, 0, 0), this.streams.progress());
    }

    @Test
    void heldChunkHoldsUpNoOther() {
        CountDownLatch held = this.holdFirst();
        List<TestChunk> chunks = chunks(3);
        TestChunk first = chunks.get(0);
        TestChunk second = chunks.get(1);
        TestChunk third = chunks.get(2);
        assertEquals(List.of(), this.send(2, chunks));
        Threads.await(held);
        awaitEncoded(second, third);

        assertEquals(List.of(second, third), this.send(2, chunks));
        assertEquals(List.of(), this.send(2, List.of(first)));
        this.release.countDown();
        awaitEncoded(first);
        assertEquals(List.of(first), this.send(2, List.of(first)));
    }

    /** One of the two places ahead is the held chunk's, and the others go through the second. */
    @Test
    void smallestBatchOvertakesAHeldChunk() {
        CountDownLatch held = this.holdFirst();
        List<TestChunk> lacking = chunks(4);
        this.send(1, lacking);
        Threads.await(held);

        for (int i = 1; i < 4; i++) {
            TestChunk next = lacking.get(1);
            awaitEncoded(next);
            assertEquals(List.of(next), this.send(1, lacking));
            lacking.remove(next);
        }
        assertEquals(1, lacking.size());
    }

    @Test
    void copyThatIsOutOfDateIsNeverSent() {
        CountDownLatch held = this.holdFirst();
        TestChunk chunk = new TestChunk(0);
        this.send(1, List.of(chunk));
        Threads.await(held);
        chunk.revision++;
        this.release.countDown();
        awaitEncoded(chunk);

        assertEquals(List.of(), this.send(1, List.of(chunk)));
        assertEquals(new StreamingProgress(2, 0, 1, 0), this.streams.progress());
        awaitEncoded(chunk);
        assertEquals(List.of(chunk), this.send(1, List.of(chunk)));
        assertArrayEquals(new byte[] {1}, Objects.requireNonNull(chunk.encoded()));
    }

    @Test
    void chunkThatAlwaysChangesIsBuiltByTheHost() {
        TestChunk chunk = new TestChunk(0);
        this.send(1, List.of(chunk));
        for (int i = 1; i < ChunkStreams.MAX_REFUSALS; i++) {
            awaitEncoded(chunk);
            chunk.revision++;
            assertEquals(List.of(), this.send(1, List.of(chunk)));
        }

        awaitEncoded(chunk);
        chunk.revision++;
        assertEquals(List.of(chunk), this.send(1, List.of(chunk)));
        assertNull(chunk.encoded(), "the packet would get a copy that is out of date");
        assertEquals(1, this.streams.progress().builtByHost());
    }

    @Test
    void copyThatNobodyAsksForIsDropped() {
        List<TestChunk> chunks = chunks(2);
        TestChunk unused = chunks.get(0);
        TestChunk wanted = chunks.get(1);
        this.send(2, chunks);
        awaitEncoded(unused, wanted);

        for (int i = 0; i <= ChunkStreams.KEPT_TICKS; i++) {
            assertTrue(unused.hasBegun());
            this.streams.pump();
            this.send(1, List.of(wanted));
        }
        assertFalse(unused.hasBegun());
        assertTrue(wanted.hasBegun());
    }

    /** The turn that is over too late has nobody left to give its result to. */
    @Test
    void droppedCopyStaysAwayWhenItsTurnEnds() {
        CountDownLatch held = this.holdFirst();
        TestChunk chunk = new TestChunk(0);
        this.send(1, List.of(chunk));
        Threads.await(held);
        for (int i = 0; i <= ChunkStreams.KEPT_TICKS; i++) {
            this.streams.pump();
        }
        assertFalse(chunk.hasBegun());

        this.release.countDown();
        Threads.await(() -> this.pool.runningTurns().isEmpty(), "the held turn did not end");
        assertNull(chunk.encoded());
    }

    @Test
    void playerWithoutRoomIsSentItsNearestChunk() {
        List<TestChunk> others = chunks(ChunkStreams.MAX_KEPT);
        for (TestChunk chunk : others) {
            this.send(1, List.of(chunk));
        }

        List<TestChunk> lacking = List.of(new TestChunk(-1), new TestChunk(-2));
        assertEquals(List.of(lacking.getFirst()), this.send(2, lacking));
        assertEquals(1, this.streams.progress().builtByHost());

        // In the tick after the next, nobody has asked for the others in time.
        this.streams.pump();
        this.streams.pump();
        assertEquals(List.of(), this.send(2, lacking));
        assertTrue(lacking.getFirst().hasBegun());
        assertFalse(others.getFirst().hasBegun());
        assertTrue(others.getLast().hasBegun());
    }

    @Test
    void afterTheEndTheHostBuildsWhatIsSent() {
        TestChunk chunk = new TestChunk(0);
        this.send(1, List.of(chunk));
        this.streams.close();
        assertFalse(chunk.hasBegun());
        assertEquals(List.of(chunk), this.send(1, List.of(chunk)));
        assertNull(chunk.encoded());
    }
}
