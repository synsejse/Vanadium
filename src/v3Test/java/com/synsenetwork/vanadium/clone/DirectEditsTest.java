package com.synsenetwork.vanadium.clone;

import com.synsenetwork.vanadium.commands.DirectEdit;
import com.synsenetwork.vanadium.commands.DirectEdits;
import com.synsenetwork.vanadium.commands.EditArea;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The order that fills and clones share, with edits that only note their visits. The test's thread is the server's. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class DirectEditsTest {
    private static final BoundingBox A = new BoundingBox(-5, 0, -5, 4, 9, 4);
    private static final BoundingBox B = A.moved(100, 0, 0);
    private static final BoundingBox C = A.moved(200, 0, 0);
    private static final BoundingBox D = A.moved(300, 0, 0);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private final class NotingEdit implements DirectEdit {
        final String name;
        final EditArea area;
        int visitsLeft;
        boolean loaded = true;
        boolean fails;
        boolean failsToCancel;
        boolean cancelled;

        NotingEdit(String name, EditArea area, int visits) {
            this.name = name;
            this.area = area;
            this.visitsLeft = visits;
        }

        @Override
        public String command() {
            return this.name;
        }

        @Override
        public EditArea area() {
            return this.area;
        }

        @Override
        public boolean visit(long budgetNanos) {
            assertFalse(DirectEditsTest.this.edits.runNext(), "a visit within a visit");
            if (!this.loaded) {
                return false;
            }
            if (this.fails) {
                throw new IllegalStateException("the edit that is meant to fail");
            }
            DirectEditsTest.this.visits.add(this.name);
            this.visitsLeft--;
            return true;
        }

        @Override
        public boolean isEnded() {
            return this.visitsLeft == 0;
        }

        @Override
        public void cancel(String reason) {
            this.visitsLeft = 0;
            this.cancelled = true;
            if (this.failsToCancel) {
                throw new IllegalStateException("the end that is meant to fail");
            }
        }
    }

    private final DirectEdits edits = new DirectEdits();

    /** The names of the edits that had a visit. */
    private final List<String> visits = new ArrayList<>();

    private NotingEdit add(String name, EditArea area, int visits) {
        NotingEdit edit = new NotingEdit(name, area, visits);
        this.edits.add(edit);
        return edit;
    }

    private static EditArea fill(BoundingBox region) {
        return EditArea.writing(Level.OVERWORLD, region);
    }

    private static EditArea clone(BoundingBox source, BoundingBox destination) {
        return EditArea.copying(Level.OVERWORLD, source, Level.OVERWORLD, destination);
    }

    private void runAll() {
        while (this.edits.count(DirectEdit.class) > 0) {
            assertTrue(this.edits.runNext(), "nothing goes on");
        }
    }

    private static void assertConflict(boolean expected, EditArea one, EditArea other) {
        assertEquals(expected, one.conflictsWith(other));
        assertEquals(expected, other.conflictsWith(one));
    }

    @Test
    void onlyWritesConflict() {
        assertConflict(true, fill(A), fill(A));
        assertConflict(true, fill(A), clone(A, B));
        assertConflict(true, fill(A), clone(B, A));
        assertConflict(true, clone(A, B), clone(B, C));
        assertConflict(true, clone(A, C), clone(B, C));
        assertConflict(false, clone(A, B), clone(A, C));
        assertConflict(false, fill(A), clone(B, C));
        assertConflict(false, fill(A), EditArea.writing(Level.NETHER, A));
        assertConflict(true, EditArea.writing(Level.NETHER, B),
                EditArea.copying(Level.OVERWORLD, A, Level.NETHER, B));
    }

    /** A block takes its shape from the ones beside it, also diagonally for redstone wire. */
    @Test
    void aWriteReachesOneBlockFurther() {
        assertConflict(true, fill(A), fill(A.moved(10, 10, 10)));
        assertConflict(false, fill(A), fill(A.moved(11, 0, 0)));
        assertConflict(true, fill(A), clone(A.moved(10, 0, 0), B));
        assertConflict(false, fill(A), clone(A.moved(11, 0, 0), B));
    }

    /** The third has nothing to do with the first, but what it needs comes only after that. */
    @Test
    void aChainRunsInItsOrderAndHoldsUpNobodyElse() {
        NotingEdit first = this.add("fill A", fill(A), 2);
        first.loaded = false;
        this.add("clone A to B", clone(A, B), 2);
        this.add("clone B to C", clone(B, C), 2);
        this.add("fill D", fill(D), 2);
        this.add("nether", EditArea.writing(Level.NETHER, A), 2);
        while (this.edits.runNext()) {
            assertTrue(first.visitsLeft > 0);
        }
        assertEquals(List.of("fill D", "nether", "fill D", "nether"), this.visits);

        this.visits.clear();
        first.loaded = true;
        this.runAll();
        assertEquals(List.of("fill A", "fill A", "clone A to B", "clone A to B", "clone B to C", "clone B to C"),
                this.visits);
    }

    /** The same boxes entered the other way round: each one overwrites what the one before has read. */
    @Test
    void theOppositeChainRunsInItsOrder() {
        this.add("clone B to C", clone(B, C), 2);
        this.add("clone A to B", clone(A, B), 2);
        this.add("fill A", fill(A), 2);
        this.runAll();
        assertEquals(List.of("clone B to C", "clone B to C", "clone A to B", "clone A to B", "fill A", "fill A"),
                this.visits);
    }

    /** After each visit another command is entered that one visit completes. */
    @Test
    void newEditsDoNotKeepAnOldOneFromItsTurn() {
        NotingEdit old = this.add("old", fill(A), 10);
        int added = 0;
        while (!old.isEnded()) {
            // Only commands already in the queue can go before the old one in this round.
            int before = old.visitsLeft;
            int ahead = this.edits.count(DirectEdit.class) - 1;
            for (int i = 0; i <= ahead && old.visitsLeft == before; i++) {
                this.add("new", fill(C.moved(0, 0, 100 * added++)), 1);
                assertTrue(this.edits.runNext());
            }
            assertEquals(before - 1, old.visitsLeft, "a later command jumped the queue");
        }
    }

    /** One that had to wait is the next once it can go on. */
    @Test
    void waitingCostsNoTurn() {
        NotingEdit late = this.add("late", fill(A), 1);
        late.loaded = false;
        this.add("one", fill(B), 5);
        this.add("two", fill(C), 5);
        assertTrue(this.edits.runNext());
        late.loaded = true;
        assertTrue(this.edits.runNext());
        assertEquals(List.of("one", "late"), this.visits);
    }

    @Test
    void aFailureEndsOnlyItsEdit() {
        NotingEdit failing = this.add("failing", fill(A), 2);
        failing.fails = true;
        failing.failsToCancel = true;
        this.add("next", clone(A, B), 1);
        this.runAll();
        assertTrue(failing.cancelled);
        assertEquals(List.of("next"), this.visits);
    }

    @Test
    void stoppingKeepsTheOrderAndGetsPastWhatCannotEnd() {
        NotingEdit missing = this.add("missing", fill(D), 2);
        missing.loaded = false;
        this.add("fill A", fill(A), 2);
        NotingEdit failing = this.add("failing", clone(A, B), 1);
        failing.fails = true;
        failing.failsToCancel = true;
        this.add("clone B to C", clone(B, C), 1);
        this.add("fill B", fill(B), 1);

        // The last turn was not the first edit's.
        assertTrue(this.edits.runNext());
        this.edits.close();
        assertEquals(List.of("fill A", "fill A", "clone B to C", "fill B"), this.visits);
        assertTrue(missing.cancelled && failing.cancelled);
        assertEquals(0, this.edits.count(DirectEdit.class));

        assertTrue(this.edits.isClosed());
        assertThrows(IllegalStateException.class, () -> this.add("late", fill(A), 1));
    }
}
