package com.synsenetwork.vanadium.tick;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SpareTimeTest {
    /** Until the next tick. */
    private static final long PLENTY = TimeUnit.SECONDS.toNanos(1);
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /** Work whose steps each take a slice. */
    private static final class SlowWork implements SpareTime.Work {
        private final int steps;
        private int done;

        private SlowWork(int steps) {
            this.steps = steps;
        }

        @Override
        public boolean step() {
            if (this.done == this.steps) {
                return false;
            }

            long end = System.nanoTime() + STEP_NANOS;
            while (System.nanoTime() < end) {
                Thread.onSpinWait();
            }
            this.done++;
            return true;
        }
    }

    private final SpareTime spare = new SpareTime();

    /** What the steps of a test noted. */
    private final List<String> order = new ArrayList<>();

    @Test
    void aSliceEndsAfterTheStepThatFillsItAndPacketsGetTheirTurn() {
        SlowWork work = this.addSlow(3);
        assertTrue(this.spare.use(PLENTY));
        assertEquals(1, work.done);
        assertTrue(this.spare.use(PLENTY));
        assertEquals(2, work.done);
    }

    private SlowWork addSlow(int steps) {
        SlowWork work = new SlowWork(steps);
        this.spare.add(work);
        return work;
    }

    @Test
    void nothingStartsShortlyBeforeTheNextTick() {
        SlowWork work = this.addSlow(1);
        assertFalse(this.spare.use(TimeUnit.MILLISECONDS.toNanos(1)));
        assertEquals(0, work.done);
    }

    @Test
    void aServerWithoutSpareTimeStillFinishesTheWork() {
        SlowWork work = this.addSlow(3);
        for (int tick = 1; !this.spare.isEmpty(); tick++) {
            assertTrue(tick < 10, "never finished");
            assertFalse(this.spare.use(-1));
            this.spare.waitEnded();
        }
        assertEquals(3, work.done);
    }

    @Test
    void aTickThatHadSpareTimeDoesNoMoreWorkWhenItEnds() {
        SlowWork work = this.addSlow(3);
        this.spare.use(PLENTY);
        this.spare.waitEnded();
        assertEquals(1, work.done);
        this.spare.waitEnded();
        assertEquals(2, work.done);
    }

    @Test
    void whatAPlayerWaitsForGoesFirst() {
        this.spare.add(this.noting("saving"));
        this.spare.add(this.noting("more saving"));
        this.spare.addUrgent(this.noting("a join"));
        this.spare.addUrgent(this.noting("another join"));
        this.finish();
        assertEquals(List.of("a join", "another join", "saving", "more saving"), this.order);
        assertTrue(this.spare.isEmpty());
    }

    /** Work of a single step. */
    private SpareTime.Work noting(String name) {
        return () -> {
            this.order.add(name);
            return false;
        };
    }

    /** Works for as many slices as there is work for. */
    private void finish() {
        int slices = 0;
        while (this.spare.use(PLENTY)) {
            slices++;
            assertTrue(slices < 10, "never finished");
        }
    }

    @Test
    void whatAPlayerWaitsForSharesTheTimeWithEndlessChunkTasks() {
        SlowWork work = this.addSlowUrgent(50);
        long chunkNanos = 0;
        while (!this.spare.isEmpty()) {
            if (this.spare.takeTurn()) {
                continue;
            }

            chunkNanos += 100_000;
            this.spare.chunksWorked(100_000);
            assertTrue(chunkNanos < TimeUnit.SECONDS.toNanos(30), "never finished");
        }
        assertEquals(50, work.done);
        // At least as much as the 50 ms of the steps but the last, however long the machine paused them.
        assertTrue(chunkNanos >= 49 * STEP_NANOS, "chunk tasks had only " + chunkNanos + " ns");
    }

    private SlowWork addSlowUrgent(int steps) {
        SlowWork work = new SlowWork(steps);
        this.spare.addUrgent(work);
        return work;
    }

    @Test
    void chunkTasksLeaveNoDebtWhileNobodyWaits() {
        this.spare.chunksWorked(TimeUnit.SECONDS.toNanos(5));
        SlowWork work = this.addSlowUrgent(2);
        assertTrue(this.spare.takeTurn());
        assertFalse(this.spare.takeTurn());
        assertEquals(1, work.done);
    }

    @Test
    void workThatCanWaitLeavesTheTimeToChunkTasks() {
        SlowWork work = this.addSlow(1);
        assertFalse(this.spare.takeTurn());
        assertEquals(0, work.done);
    }

    @Test
    void workRunsInTheOrderItWasAddedAndMayAddMore() {
        this.spare.add(() -> {
            this.order.add("first");
            this.spare.add(this.noting("added by the first"));
            return false;
        });
        this.spare.add(this.noting("second"));
        this.finish();
        assertEquals(List.of("first", "second", "added by the first"), this.order);
        assertFalse(this.spare.use(PLENTY));
    }

    @Test
    void aStepThatFailsDoesNotRunAgain() {
        this.spare.addUrgent(() -> {
            this.order.add("fails");
            throw new IllegalStateException("a failing step");
        });
        SlowWork work = this.addSlow(1);
        assertThrows(IllegalStateException.class, () -> this.spare.use(PLENTY));
        this.spare.use(PLENTY);
        assertEquals(List.of("fails"), this.order);
        assertEquals(1, work.done);
    }

    /** A step may read something that the server waits for, and works on other things meanwhile. */
    @Test
    void aStepThatWaitsDoesNotRunInsideItself() {
        this.spare.add(() -> {
            assertTrue(this.order.isEmpty(), "it runs inside itself");
            this.order.add("begins to wait");
            this.finish();
            this.order.add("goes on");
            return false;
        });
        this.spare.add(this.noting("other work"));
        this.spare.use(PLENTY);
        assertEquals(List.of("begins to wait", "other work", "goes on"), this.order);
        assertTrue(this.spare.isEmpty());
    }

    @Test
    void aStoppingServerDropsWhatIsLeftAndWhateverComesLater() {
        SlowWork saving = this.addSlow(3);
        SlowWork joining = this.addSlowUrgent(3);
        this.spare.use(PLENTY);
        this.spare.stop();
        assertTrue(this.spare.isEmpty());

        SlowWork late = this.addSlow(1);
        SlowWork lateUrgent = this.addSlowUrgent(1);
        assertFalse(this.spare.use(PLENTY));
        assertFalse(this.spare.takeTurn());
        this.spare.waitEnded();
        assertEquals(List.of(0, 1, 0, 0), List.of(saving.done, joining.done, late.done, lateUrgent.done));
    }
}
