package com.synsenetwork.vanadium.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

final class InsideBlockSweepTest {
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
