package com.synsenetwork.vanadium.save;

import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a chunk that could not be saved is tried again, when one may leave, and what is said of one that had to go. The
 * ends of encoders come in each order that matters, told by the test instead of by their threads.
 */
final class KeptChunksTest {
    private static final long START = 1_000;
    private static final long CHUNK = -7;
    private static final long OTHER = 12;

    private final KeptChunks kept = new KeptChunks();

    @Test
    void aFailedCopyWaitsForItsTurnEachTime() {
        this.kept.keep(CHUNK, START);
        long now = START;
        for (int i = 0; i < 3; i++) {
            assertEquals(LongList.of(), this.kept.takeDue(now));
            assertEquals(LongList.of(), this.kept.takeDue(now + KeptChunks.RETRY_MILLIS - 1));
            now += KeptChunks.RETRY_MILLIS;
            assertEquals(LongList.of(CHUNK), this.kept.takeDue(now));
        }
    }

    @Test
    void aNewFailurePostponesOnlyItsOwnChunk() {
        this.kept.keep(CHUNK, START);
        this.kept.keep(OTHER, START + 1);
        this.kept.keep(CHUNK, START + 2);

        assertEquals(LongList.of(OTHER), this.kept.takeDue(START + 1 + KeptChunks.RETRY_MILLIS));
        assertEquals(LongList.of(CHUNK), this.kept.takeDue(START + 2 + KeptChunks.RETRY_MILLIS));
    }

    @Test
    void aKeptChunkGoesOnceItsCopyIsEncoded() {
        this.kept.keep(CHUNK, START);
        this.kept.keep(OTHER, START);
        KeptChunks.Encoding encoding = this.kept.beginEncoding(OTHER);
        assertEquals(LongList.of(), this.kept.takeDue(START), "the copy is not encoded yet");

        encoding.succeed();
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(OTHER), this.kept.takeDue(START));
        assertFalse(this.kept.isKept(OTHER));
        assertEquals(LongList.of(CHUNK), this.kept.takeAll());
    }

    /** Else each save of a chunk in the world would be taken for one of a chunk that waits to leave. */
    @Test
    void anEncodedCopyOfAnotherChunkKeepsNothing() {
        this.kept.beginEncoding(CHUNK).succeed();
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(), this.kept.takeAll());
        assertFalse(this.kept.awaitEncoding(CHUNK));
    }

    @Test
    void aChunkThatLeavesWaitsForItsEncoder() {
        KeptChunks.Encoding encoding = this.kept.beginEncoding(CHUNK);
        assertTrue(this.kept.awaitEncoding(CHUNK));
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(), this.kept.takeAll());

        encoding.succeed();
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(CHUNK), this.kept.takeDue(START));
        assertEquals(LongList.of(), this.kept.takeDue(START), "it was due twice");
        assertFalse(this.kept.awaitEncoding(CHUNK));
    }

    /** As for a save before the chunk began to leave, which looks clean by then. */
    @Test
    void aFailedEncoderIsReportedForAChunkThatIsStillHere() {
        KeptChunks.Encoding encoding = this.kept.beginEncoding(CHUNK);
        assertTrue(this.kept.awaitEncoding(CHUNK));
        encoding.fail();

        assertSame(encoding, this.kept.pollFailed());
        assertFalse(encoding.hasLeft());
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(), this.kept.takeAll(), "it may not leave");
        assertEquals(0, this.kept.takeLost());
    }

    /** The chunk has changed meanwhile. Only its newest copy says whether the file has all changes. */
    @Test
    void onlyTheNewestCopyCountsInWhicheverOrderTheyEnd() {
        for (boolean isNewestFirst : new boolean[] {true, false}) {
            KeptChunks.Encoding old = this.kept.beginEncoding(CHUNK);
            assertTrue(this.kept.awaitEncoding(CHUNK));
            KeptChunks.Encoding newest = this.kept.beginEncoding(CHUNK);
            if (isNewestFirst) {
                newest.fail();
                old.succeed();
            } else {
                old.succeed();
                newest.fail();
            }

            assertSame(newest, this.kept.pollFailed());
            assertNull(this.kept.pollFailed());
            assertEquals(LongList.of(), this.kept.takeAll(), "the old copy let the chunk go");
        }

        KeptChunks.Encoding old = this.kept.beginEncoding(CHUNK);
        KeptChunks.Encoding newest = this.kept.beginEncoding(CHUNK);
        assertTrue(this.kept.awaitEncoding(CHUNK));
        old.fail();
        assertNull(this.kept.pollFailed(), "the newest copy has what the old one had");
        newest.succeed();
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(CHUNK), this.kept.takeAll());
    }

    @Test
    void aFailureFollowsAChunkBackIntoTheWorld() {
        KeptChunks.Encoding encoding = this.kept.beginEncoding(CHUNK);
        assertTrue(this.kept.awaitEncoding(CHUNK));
        this.kept.release(CHUNK);

        encoding.fail();
        assertSame(encoding, this.kept.pollFailed());
        assertFalse(encoding.hasLeft());
    }

    /** The failed copy is of the old chunk, and the new one in its place has nothing to do with it. */
    @Test
    void aFailureAfterTheChunkHasLeftIsNotThatOfItsReplacement() {
        KeptChunks.Encoding last = this.kept.beginEncoding(CHUNK);
        this.kept.noteLeft(CHUNK);
        KeptChunks.Encoding replacement = this.kept.beginEncoding(CHUNK);
        assertTrue(this.kept.awaitEncoding(CHUNK));

        last.fail();
        assertSame(last, this.kept.pollFailed());
        assertTrue(last.hasLeft());
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(), this.kept.takeAll(), "the replacement did not wait for its own copy");

        replacement.succeed();
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(CHUNK), this.kept.takeAll());
    }

    @Test
    void aChunkThatChangesWithEachCopyLeavesInTheEnd() {
        for (int i = 0; i < KeptChunks.MAX_ENCODED; i++) {
            KeptChunks.Encoding encoding = this.kept.beginEncoding(CHUNK);
            assertTrue(this.kept.awaitEncoding(CHUNK));
            encoding.succeed();
            assertNull(this.kept.pollFailed());
            assertEquals(LongList.of(CHUNK), this.kept.takeDue(START));
        }
        this.kept.beginEncoding(CHUNK);
        assertFalse(this.kept.awaitEncoding(CHUNK));
    }

    @Test
    void aChunkThatFailsNeverLeavesForHavingWaitedOften() {
        for (int i = 0; i < 3 * KeptChunks.MAX_ENCODED; i++) {
            KeptChunks.Encoding encoding = this.kept.beginEncoding(CHUNK);
            assertTrue(this.kept.awaitEncoding(CHUNK));
            encoding.fail();
            assertSame(encoding, this.kept.pollFailed());
            this.kept.keep(CHUNK, START);
        }
        assertTrue(this.kept.isKept(CHUNK));
    }

    /** The storage runs it on a thread of its own, and a second one must not wait for that. */
    @Test
    void anEncoderRunsOnceAndOnTheThreadThatAsks() {
        KeptChunks.Encoding encoding = this.kept.beginEncoding(CHUNK);
        assertTrue(this.kept.awaitEncoding(CHUNK));
        CompoundTag data = new CompoundTag();
        List<Thread> encoders = new ArrayList<>();

        assertSame(data, encoding.encode(() -> {
            assertNull(this.kept.pollFailed());
            assertEquals(LongList.of(), this.kept.takeAll(), "the chunk left before its copy was encoded");
            encoders.add(Thread.currentThread());
            return data;
        }));

        assertEquals(List.of(Thread.currentThread()), encoders);
        assertNull(this.kept.pollFailed());
        assertEquals(LongList.of(CHUNK), this.kept.takeAll());
    }

    /** Who waits for the save may begin the next one at once, and that has to find the chunk unsaved. */
    @Test
    void aBrokenEncoderIsKnownWhenTheStorageHearsOfIt() {
        KeptChunks.Encoding encoding = this.kept.beginEncoding(CHUNK);
        IllegalStateException thrown = new IllegalStateException("a broken chunk");

        assertSame(thrown, assertThrows(IllegalStateException.class, () -> encoding.encode(() -> {
            throw thrown;
        })));
        assertSame(encoding, this.kept.pollFailed());
        assertFalse(encoding.hasLeft());
    }

    /** The storage reports a failure that the encoder has reported already, or one of a later write. */
    @Test
    void anEncodingEndsOnce() {
        KeptChunks.Encoding failed = this.kept.beginEncoding(CHUNK);
        this.kept.noteLeft(CHUNK);
        failed.fail();
        failed.fail();
        assertSame(failed, this.kept.pollFailed());
        assertNull(this.kept.pollFailed());

        KeptChunks.Encoding encoded = this.kept.beginEncoding(OTHER);
        encoded.succeed();
        encoded.fail();
        assertNull(this.kept.pollFailed());
    }

    /** All encoders end at once, as far as the machine lets them, while the owner takes note of it. */
    @Test
    void noEndIsMissedWhenEncodersRace() throws InterruptedException {
        int threads = 4;
        int chunksPerThread = 1_000;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> encoders = new ArrayList<>();
        for (int thread = 0; thread < threads; thread++) {
            List<KeptChunks.Encoding> encodings = new ArrayList<>();
            for (int i = 0; i < chunksPerThread; i++) {
                long chunk = thread * chunksPerThread + i;
                encodings.add(this.kept.beginEncoding(chunk));
                assertTrue(this.kept.awaitEncoding(chunk));
            }
            encoders.add(Thread.ofPlatform().daemon().start(() -> endAll(start, encodings)));
        }

        start.countDown();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        int failed = 0;
        int ready = 0;
        while (failed + ready < threads * chunksPerThread) {
            while (this.kept.pollFailed() != null) {
                failed++;
            }
            ready += this.kept.takeDue(START).size();
            assertTrue(System.nanoTime() - end < 0, "some ends were missed");
            Thread.onSpinWait();
        }
        for (Thread encoder : encoders) {
            encoder.join();
        }
        assertEquals(threads * chunksPerThread / 2, failed);
        assertEquals(threads * chunksPerThread / 2, ready);
    }

    /** Every other one fails. */
    private static void endAll(CountDownLatch start, List<KeptChunks.Encoding> encodings) {
        try {
            if (!start.await(10, TimeUnit.SECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        for (int i = 0; i < encodings.size(); i++) {
            if (i % 2 == 0) {
                encodings.get(i).succeed();
            } else {
                encodings.get(i).fail();
            }
        }
    }

    /** The chunk that is loaded in the place of a lost one comes from the old file. Its copies prove nothing. */
    @Test
    void aLaterChunkInItsPlaceDoesNotMakeUpForALostOne() {
        this.kept.keep(CHUNK, START);
        this.kept.noteLost();
        this.kept.noteLeft(CHUNK);

        this.kept.beginEncoding(CHUNK).succeed();
        assertNull(this.kept.pollFailed());
        assertEquals(1, this.kept.takeLost());
        assertEquals(0, this.kept.takeLost(), "the loss was reported twice");
    }

    @Test
    void oneTooManyIsToldAndNoneIsDropped() {
        for (int chunk = 0; chunk < KeptChunks.MAX_KEPT; chunk++) {
            this.kept.keep(chunk, START);
        }
        this.kept.keep(0, START);
        assertFalse(this.kept.hasTooMany());

        this.kept.keep(CHUNK, START);
        assertTrue(this.kept.hasTooMany());
        assertEquals(KeptChunks.MAX_KEPT + 1, this.kept.takeAll().size());

        this.kept.noteLeft(0);
        assertFalse(this.kept.hasTooMany());
    }

    /** Many leave at once when a player does. Only failures say that something is wrong. */
    @Test
    void chunksThatWaitForTheirEncodersAreNotTooMany() {
        for (int chunk = 0; chunk < 2 * KeptChunks.MAX_KEPT; chunk++) {
            KeptChunks.Encoding encoding = this.kept.beginEncoding(chunk);
            assertTrue(this.kept.awaitEncoding(chunk));
            encoding.succeed();
        }
        assertNull(this.kept.pollFailed());
        assertFalse(this.kept.hasTooMany());
        assertEquals(2 * KeptChunks.MAX_KEPT, this.kept.takeDue(START).size());
    }
}
