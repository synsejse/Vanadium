package com.synsenetwork.vanadium.save;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When a chunk whose data could not be copied is tried again, and that it is known until a copy works. */
final class FailedSavesTest {
    private static final long NOW = 1_000_000;
    private static final long DUE = NOW + FailedSaves.RETRY_MILLIS;

    private final FailedSaves failed = new FailedSaves();

    @Test
    void aChunkThatHasNotFailedIsNeverHeldBack() {
        assertTrue(this.failed.mayTry(1, NOW));
        assertFalse(this.failed.isFirstDue(NOW));

        this.failed.noteFailed(2, NOW);
        assertTrue(this.failed.mayTry(1, NOW));
    }

    @Test
    void aFailedChunkWaitsForItsTime() {
        this.failed.noteFailed(1, NOW);
        assertFalse(this.failed.mayTry(1, DUE - 1));
        assertFalse(this.failed.isFirstDue(DUE - 1));
        assertTrue(this.failed.mayTry(1, DUE));
        assertTrue(this.failed.isFirstDue(DUE));
    }

    @Test
    void itIsKnownUntilACopyWorks() {
        this.failed.noteFailed(1, NOW);
        this.failed.noteFailed(1, DUE);
        assertEquals(LongSet.of(1), this.failed.chunks());

        this.failed.noteSaved(1);
        assertTrue(this.failed.chunks().isEmpty());
        assertTrue(this.failed.mayTry(1, DUE));
    }

    /** As when all of them have failed in the same autosave. */
    @Test
    void chunksThatFailAgainTakeTurns() {
        int chunks = 100;
        for (int chunk = 0; chunk < chunks; chunk++) {
            this.failed.noteFailed(chunk, NOW);
        }

        LongSet tried = new LongOpenHashSet();
        long now = DUE;
        for (int turn = 0; turn < chunks; turn++) {
            assertTrue(this.failed.isFirstDue(now));
            long chunk = this.failed.first();
            assertTrue(tried.add(chunk), "a chunk was tried twice before the others");
            this.failed.noteFailed(chunk, now);

            assertFalse(this.failed.isFirstDue(now), "two failed in the same tick");
            for (int other = 0; other < chunks; other++) {
                assertFalse(this.failed.mayTry(other, now));
            }
            now += FailedSaves.SPACING_MILLIS;
        }
        assertEquals(chunks, this.failed.chunks().size());
    }

    /** Once the reason is gone, nobody has to wait for the spacing. */
    @Test
    void chunksThatWorkAgainDoNotHoldBackTheOthers() {
        this.failed.noteFailed(1, NOW);
        this.failed.noteFailed(2, NOW);

        this.failed.noteSaved(this.failed.first());
        assertTrue(this.failed.isFirstDue(DUE));
        assertEquals(2, this.failed.first());
    }

    @Test
    void oneTooManyIsToldAndNoneIsDropped() {
        for (int chunk = 0; chunk < FailedSaves.MAX_FAILED; chunk++) {
            this.failed.noteFailed(chunk, NOW);
        }
        this.failed.noteFailed(0, DUE);
        assertFalse(this.failed.hasTooMany(), "a chunk that failed twice was counted twice");

        this.failed.noteFailed(FailedSaves.MAX_FAILED, NOW);
        assertTrue(this.failed.hasTooMany());
        assertEquals(FailedSaves.MAX_FAILED + 1, this.failed.chunks().size());

        this.failed.noteSaved(0);
        assertFalse(this.failed.hasTooMany());
    }

    /** Others count them, and only a copy that works may make them fewer. */
    @Test
    void theViewCannotBeChanged() {
        this.failed.noteFailed(1, NOW);
        assertThrows(UnsupportedOperationException.class, () -> this.failed.chunks().remove(1));
    }
}
