package com.synsenetwork.vanadium.fill;

import com.synsenetwork.vanadium.commands.DirectEdits;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the server's. Time can end a visit early, so the tests count visits only from above. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class FillRequestsTest {
    /** Across zero, and too large for one visit. */
    private static final BoundingBox LARGE = new BoundingBox(-9, -3, -7, 10, 6, 8);
    private static final BoundingBox SMALL = new BoundingBox(40, 0, 40, 41, 1, 41);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** A level and a sender that note what they are asked to do. */
    private static final class NotingHost implements FillHost {
        final List<BlockPos> placed = new ArrayList<>();
        final List<BlockPos> updated = new ArrayList<>();
        final List<String> reports = new ArrayList<>();
        Predicate<BlockPos> changes = _ -> true;
        Predicate<BlockPos> loaded = _ -> true;
        boolean gone;

        /** Edits work up to this many, and the next one fails. */
        int failAfter = Integer.MAX_VALUE;
        int edits;

        @Override
        public boolean begin() {
            return !this.gone;
        }

        @Override
        public boolean prepare(BlockPos pos) {
            return this.loaded.test(pos);
        }

        @Override
        public boolean place(BlockPos pos) {
            assertTrue(this.updated.isEmpty(), "a neighbour heard of the fill before all blocks were placed");
            this.edit();
            if (!this.changes.test(pos)) {
                return false;
            }
            this.placed.add(pos.immutable());
            return true;
        }

        @Override
        public int placedCount() {
            return this.placed.size();
        }

        @Override
        public BlockPos placedAt(int index) {
            return this.placed.get(index);
        }

        @Override
        public void updateNeighbours(int index) {
            this.edit();
            this.updated.add(this.placed.get(index));
        }

        private void edit() {
            if (this.edits == this.failAfter) {
                throw new IllegalStateException("the edit that is meant to fail");
            }
            this.edits++;
        }

        @Override
        public void reportDone(int changed) {
            this.reports.add("done " + changed);
        }

        @Override
        public void reportUnchanged() {
            this.reports.add("unchanged");
        }

        @Override
        public void reportCancelled(int changed, String reason) {
            this.reports.add("cancelled " + changed);
        }
    }

    private final DirectEdits edits = new DirectEdits();
    private final FillRequests requests = new FillRequests(this.edits);

    private NotingHost submit(ResourceKey<Level> dimension, BoundingBox region) {
        NotingHost host = new NotingHost();
        this.requests.submit(new FillRequest(dimension, region, host));
        return host;
    }

    private void runAll() {
        while (this.requests.size() > 0) {
            assertTrue(this.edits.runNext(), "nothing goes on");
        }
    }

    /** In the order of vanilla's own iterator. */
    private static List<BlockPos> positions(BoundingBox region) {
        List<BlockPos> positions = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(region.minX(), region.minY(), region.minZ(),
                region.maxX(), region.maxY(), region.maxZ())) {
            positions.add(pos.immutable());
        }
        return positions;
    }

    @Test
    void aFullQueueRefusesBeforeEditingAndReopensAfterAVisit() {
        for (int i = 0; i < FillRequests.MAX_REQUESTS; i++) {
            this.submit(Level.OVERWORLD, SMALL);
        }
        NotingHost refused = this.submit(Level.NETHER, LARGE);
        assertEquals(List.of("cancelled 0"), refused.reports);
        assertEquals(0, refused.edits);
        assertEquals(FillRequests.MAX_REQUESTS, this.requests.size());

        while (this.requests.size() == FillRequests.MAX_REQUESTS) {
            assertTrue(this.edits.runNext());
        }
        NotingHost admitted = this.submit(Level.NETHER, SMALL);
        this.runAll();
        assertEquals(List.of("done 8"), admitted.reports);
        assertEquals(0, refused.edits);
    }

    @Test
    void placesEverythingInVanillasOrderBeforeAnyNeighbourHears() {
        NotingHost host = this.submit(Level.OVERWORLD, LARGE);
        while (this.requests.size() > 0) {
            int before = host.edits;
            assertTrue(host.reports.isEmpty(), "the result came before the end");
            assertTrue(this.edits.runNext());
            int edits = host.edits - before;
            assertTrue(edits > 0 && edits <= FillRequest.MAX_POSITIONS, () -> edits + " edits in a visit");
        }

        List<BlockPos> expected = positions(LARGE);
        assertEquals(expected, host.placed);
        assertEquals(expected, host.updated);
        assertEquals(List.of("done " + expected.size()), host.reports);
    }

    @Test
    void onlyChangedPositionsCountAndUpdate() {
        NotingHost host = this.submit(Level.OVERWORLD, LARGE);
        host.changes = pos -> pos.getX() % 3 == 0;
        this.runAll();

        List<BlockPos> expected = positions(LARGE).stream().filter(host.changes).toList();
        assertEquals(expected, host.updated);
        assertEquals(List.of("done " + expected.size()), host.reports);
    }

    @Test
    void aFillThatChangesNothingSaysSoOnce() {
        NotingHost host = this.submit(Level.OVERWORLD, LARGE);
        host.changes = _ -> false;
        this.runAll();
        assertEquals(List.of("unchanged"), host.reports);
    }

    @Test
    void missingTerrainHoldsUpNobodyElse() {
        NotingHost waiting = this.submit(Level.OVERWORLD, LARGE);
        waiting.loaded = pos -> pos.getX() < 0;
        NotingHost other = this.submit(Level.OVERWORLD, SMALL);
        while (other.reports.isEmpty()) {
            assertTrue(this.edits.runNext(), "the loaded box waits as well");
        }

        assertFalse(this.edits.runNext(), "a fill got on without its terrain");
        assertEquals(9, waiting.placed.size());
        assertTrue(waiting.reports.isEmpty());

        waiting.loaded = _ -> true;
        this.runAll();
        assertEquals(positions(LARGE), waiting.updated);
    }

    /** What unloads between the two phases is needed again. */
    @Test
    void theUpdatesWaitForTerrainToo() {
        NotingHost host = this.submit(Level.OVERWORLD, SMALL);
        host.loaded = _ -> host.placed.size() < 8;
        while (this.edits.runNext()) {
            assertTrue(host.updated.isEmpty());
        }
        assertEquals(8, host.placed.size());

        host.loaded = _ -> true;
        this.runAll();
        assertEquals(List.of("done 8"), host.reports);
    }

    @Test
    void aFillWaitsForAnEarlierOneThatItTouches() {
        NotingHost first = this.submit(Level.OVERWORLD, LARGE);
        first.loaded = _ -> false;
        NotingHost beside = this.submit(Level.OVERWORLD, LARGE.moved(LARGE.getXSpan(), 0, 0));
        NotingHost elsewhere = this.submit(Level.NETHER, LARGE);
        while (elsewhere.reports.isEmpty()) {
            assertTrue(this.edits.runNext());
        }
        assertFalse(this.edits.runNext());
        assertEquals(0, beside.edits);

        first.loaded = _ -> true;
        while (first.reports.isEmpty()) {
            assertTrue(this.edits.runNext());
            assertEquals(0, beside.edits);
        }
        this.runAll();
        assertEquals(positions(LARGE).size(), beside.placed.size());
    }

    @Test
    void aFailureReportsWhatHasChangedAndEndsOnlyItsFill() {
        NotingHost failing = this.submit(Level.OVERWORLD, LARGE);
        failing.failAfter = 5;
        NotingHost other = this.submit(Level.OVERWORLD, SMALL);
        this.runAll();
        assertEquals(List.of("cancelled 5"), failing.reports);
        assertEquals(List.of("done 8"), other.reports);
    }

    @Test
    void anUnloadedLevelEndsItsFill() {
        NotingHost host = this.submit(Level.NETHER, LARGE);
        assertTrue(this.edits.runNext());
        int placed = host.placed.size();
        host.gone = true;
        this.runAll();
        assertEquals(List.of("cancelled " + placed), host.reports);
    }

    @Test
    void stoppingFinishesWhatHasItsTerrain() {
        NotingHost complete = this.submit(Level.OVERWORLD, LARGE);
        NotingHost missing = this.submit(Level.NETHER, SMALL);
        missing.loaded = pos -> pos.getZ() == SMALL.minZ();
        this.edits.close();
        this.edits.close();

        assertEquals(positions(LARGE), complete.updated);
        assertEquals(List.of("done " + complete.placed.size()), complete.reports);
        assertEquals(List.of("cancelled 4"), missing.reports);
        assertEquals(0, this.requests.size());
    }

    @Test
    void aCrashLeavesTheLevelsAlone() {
        NotingHost host = this.submit(Level.OVERWORLD, LARGE);
        assertTrue(this.edits.runNext());
        int edits = host.edits;
        this.edits.abandon();
        this.edits.close();
        assertEquals(edits, host.edits);
        assertTrue(host.reports.isEmpty());
    }
}
