package com.synsenetwork.vanadium.entity;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class InsideBlockSweepTest {
    @Test
    void visitedBlocksSpillAndWrap() {
        InsideBlockSweep sweep = new InsideBlockSweep();
        sweep.forgetVisited();
        // Fill past VISITED_MAX_LOAD to exercise overflow spill into LongOpenHashSet.
        for (int i = 0; i < 400; i++) {
            long pos = BlockPos.asLong(i - 200, i % 16 - 8, i * 3 - 500);
            assertTrue(sweep.addVisited(pos), "first insert of " + i + " failed");
            assertFalse(sweep.addVisited(pos), "duplicate insert of " + i + " succeeded");
        }
        // Reset clears both table and overflow set.
        sweep.forgetVisited();
        long sample = BlockPos.asLong(0, 0, 0);
        assertTrue(sweep.addVisited(sample));
        assertFalse(sweep.addVisited(sample));

        // Generation wrap from -1 resets visitedGenerations to 0 and advances to 1.
        sweep.visitedGenerations[0] = -1;
        sweep.generation = -1;
        sweep.forgetVisited();
        assertEquals(1, sweep.generation);
        assertEquals(0, sweep.visitedGenerations[0]);
    }

    @Test
    void aSweepInsideAnotherGetsItsOwn() {
        InsideBlockSweep outer = InsideBlockSweep.borrow();
        InsideBlockSweep inner = InsideBlockSweep.borrow();
        assertNotSame(outer, inner);
        inner.release();
        assertNotSame(outer, InsideBlockSweep.borrow());
        outer.release();
        InsideBlockSweep reused = InsideBlockSweep.borrow();
        assertSame(outer, reused);
        reused.release();
    }
}
