package com.synsenetwork.vanadium.clone;

import com.synsenetwork.vanadium.clone.CloneOrder.Kind;
import com.synsenetwork.vanadium.commands.DirectEdit;
import com.synsenetwork.vanadium.commands.DirectEdits;
import com.synsenetwork.vanadium.commands.EditArea;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the server's. Time can end a visit early, so the tests count visits only from above. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class CloneRequestsTest {
    /** Across zero, and too large for one visit. */
    private static final BoundingBox LARGE = new BoundingBox(-9, -3, -7, 10, 6, 8);
    private static final BoundingBox SMALL = new BoundingBox(400, 0, 400, 401, 1, 401);

    /** From a source to its destination, unless a test needs another one. */
    private static final BlockPos OFFSET = new BlockPos(-100, 20, 0);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Names of blocks by position. Those that the test hasn't set are named for their position. */
    private static final class World {
        final Map<BlockPos, String> blocks = new HashMap<>();

        String get(BlockPos pos) {
            return this.blocks.getOrDefault(pos, "original " + pos.toShortString());
        }
    }

    /** Edits a {@link World} and notes what it is asked to do. */
    private static final class NotingHost implements CloneHost {
        final World world;
        final BoundingBox source;
        final BlockPos offset;
        final Map<BlockPos, String> copy = new HashMap<>();
        final List<BlockPos> placed = new ArrayList<>();
        final List<BlockPos> settled = new ArrayList<>();
        final List<BlockPos> updated = new ArrayList<>();
        final List<Integer> scheduled = new ArrayList<>();
        final List<String> reports = new ArrayList<>();
        Predicate<BlockPos> filter = _ -> true;
        Predicate<BlockPos> loaded = _ -> true;
        boolean sourceLoaded = true;
        boolean gone;
        int captures;
        int ticks;

        /** Positions of the copy that it was asked about. */
        int sorted;

        /** Edits work up to this many, and the next one fails. */
        int failAfter = Integer.MAX_VALUE;
        int edits;

        NotingHost(World world, BoundingBox source, BlockPos offset) {
            this.world = world;
            this.source = source;
            this.offset = offset;
        }

        @Override
        public boolean begin() {
            return !this.gone;
        }

        @Override
        public boolean capture() {
            if (!this.sourceLoaded) {
                return false;
            }
            this.captures++;
            positions(this.source).forEach(pos -> this.copy.put(pos, this.world.get(pos)));
            return true;
        }

        @Override
        public @Nullable Kind kindOf(BlockPos pos) {
            this.sorted++;
            return this.filter.test(pos) ? kindAt(pos) : null;
        }

        @Override
        public boolean prepare(BlockPos pos) {
            return this.loaded.test(pos);
        }

        @Override
        public boolean place(BlockPos pos) {
            assertTrue(this.settled.isEmpty(), "a block reacted before all were placed");
            this.edit();
            this.placed.add(pos);
            this.world.blocks.put(pos.offset(this.offset), this.copy.get(pos));
            return true;
        }

        @Override
        public void settle(BlockPos pos, CloneOrder order) {
            assertTrue(this.updated.isEmpty(), "a neighbour heard of the clone before all blocks had settled");
            this.edit();
            this.settled.add(pos);
        }

        @Override
        public void updateNeighbours(int index, BlockPos pos) {
            assertEquals(this.placed.get(index), pos);
            this.edit();
            this.updated.add(pos);
        }

        private void edit() {
            if (this.edits == this.failAfter) {
                throw new IllegalStateException("the edit that is meant to fail");
            }
            this.edits++;
        }

        @Override
        public int tickCount() {
            return this.ticks;
        }

        @Override
        public void scheduleTick(int index) {
            this.scheduled.add(index);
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

    /** Names all blocks of a box alike, in one visit. Stands for a {@code /fill}, whose own class is out of reach. */
    private static final class Fill implements DirectEdit {
        final World world;
        final BoundingBox region;
        final String block;
        final EditArea area;
        boolean loaded = true;
        boolean ended;

        Fill(World world, ResourceKey<Level> dimension, BoundingBox region, String block) {
            this.world = world;
            this.region = region;
            this.block = block;
            this.area = EditArea.writing(dimension, region);
        }

        @Override
        public String command() {
            return "fill";
        }

        @Override
        public EditArea area() {
            return this.area;
        }

        @Override
        public boolean visit(long budgetNanos) {
            if (!this.loaded) {
                return false;
            }
            positions(this.region).forEach(pos -> this.world.blocks.put(pos, this.block));
            this.ended = true;
            return true;
        }

        @Override
        public boolean isEnded() {
            return this.ended;
        }

        @Override
        public void cancel(String reason) {
            this.ended = true;
        }
    }

    private final World world = new World();
    private final Map<ResourceKey<Level>, World> worlds =
            Map.of(Level.OVERWORLD, this.world, Level.NETHER, new World());
    private final DirectEdits edits = new DirectEdits();
    private final CloneRequests requests = new CloneRequests(this.edits);

    private NotingHost submit(ResourceKey<Level> dimension, BoundingBox source, BlockPos offset, boolean strict) {
        NotingHost host = new NotingHost(this.worlds.get(dimension), source, offset);
        this.requests.submit(new CloneRequest(dimension, source, offset, strict, host));
        return host;
    }

    private NotingHost submit(BoundingBox source) {
        return this.submit(Level.OVERWORLD, source, OFFSET, false);
    }

    private Fill fill(ResourceKey<Level> dimension, BoundingBox region, String block) {
        Fill fill = new Fill(this.worlds.get(dimension), dimension, region, block);
        this.edits.add(fill);
        return fill;
    }

    private void runAll() {
        while (this.edits.count(DirectEdit.class) > 0) {
            assertTrue(this.edits.runNext(), "nothing goes on");
        }
    }

    private void runUntilPlaced(NotingHost host) {
        while (host.placed.isEmpty()) {
            assertTrue(this.edits.runNext(), "nothing goes on");
        }
    }

    private static Kind kindAt(BlockPos pos) {
        return Kind.values()[Math.floorMod(pos.getX() + pos.getY() + pos.getZ(), 3)];
    }

    /** In the order of vanilla's loops. */
    private static List<BlockPos> positions(BoundingBox region) {
        List<BlockPos> positions = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(region.minX(), region.minY(), region.minZ(),
                region.maxX(), region.maxY(), region.maxZ())) {
            positions.add(pos.immutable());
        }
        return positions;
    }

    private static List<BlockPos> ordered(BoundingBox region) {
        List<BlockPos> ordered = new ArrayList<>();
        for (Kind kind : Kind.values()) {
            positions(region).stream().filter(pos -> kindAt(pos) == kind).forEach(ordered::add);
        }
        return ordered;
    }

    @Test
    void boundsEachVisitAndKeepsVanillasOrder() {
        NotingHost host = this.submit(LARGE);
        host.ticks = 3;
        while (this.requests.size() > 0) {
            int before = host.edits + host.sorted;
            assertTrue(host.reports.isEmpty(), "the result came before the end");
            assertTrue(this.edits.runNext());
            int done = host.edits + host.sorted - before;
            assertTrue(done <= CloneRequest.MAX_POSITIONS, () -> done + " positions in a visit");
        }

        List<BlockPos> expected = ordered(LARGE);
        assertEquals(1, host.captures);
        assertEquals(expected, host.placed);
        assertEquals(expected, host.settled);
        assertEquals(expected.reversed(), host.updated);
        assertEquals(List.of(0, 1, 2), host.scheduled);
        assertEquals(List.of("done " + expected.size()), host.reports);
    }

    /** Somebody moves items from a chest that was placed to one that is still to come, and the other way round. */
    @Test
    void whatMovesInTheSourceMeanwhileIsNeitherLostNorCopiedTwice() {
        List<BlockPos> order = ordered(LARGE);
        BlockPos early = order.getFirst();
        BlockPos late = order.getLast();
        this.world.blocks.put(early, "chest with diamonds");
        this.world.blocks.put(late, "empty chest");
        NotingHost host = this.submit(LARGE);
        this.runUntilPlaced(host);
        assertFalse(host.placed.contains(late), "one visit placed everything");

        this.world.blocks.put(early, "empty chest");
        this.world.blocks.put(late, "chest with diamonds");
        this.runAll();
        assertEquals("chest with diamonds", this.world.get(early.offset(OFFSET)));
        assertEquals("empty chest", this.world.get(late.offset(OFFSET)));
        assertEquals("empty chest", this.world.get(early));
        assertEquals("chest with diamonds", this.world.get(late));
    }

    @Test
    void anEditOfAPlacedBlockStaysAndAnEarlierOneIsReplaced() {
        List<BlockPos> order = ordered(LARGE);
        NotingHost host = this.submit(LARGE);
        this.runUntilPlaced(host);
        this.world.blocks.put(order.getFirst().offset(OFFSET), "edit");
        this.world.blocks.put(order.getLast().offset(OFFSET), "edit");
        this.runAll();
        assertEquals("edit", this.world.get(order.getFirst().offset(OFFSET)));
        assertEquals(this.world.get(order.getLast()), this.world.get(order.getLast().offset(OFFSET)));
    }

    @Test
    void aStrictCloneTellsNobody() {
        NotingHost host = this.submit(Level.OVERWORLD, LARGE, OFFSET, true);
        host.ticks = 2;
        this.runAll();
        assertEquals(ordered(LARGE), host.placed);
        assertEquals(0, host.settled.size() + host.updated.size());
        assertEquals(2, host.scheduled.size());
    }

    @Test
    void theFilterLeavesTheDestinationAlone() {
        NotingHost host = this.submit(LARGE);
        host.filter = pos -> pos.getX() % 3 == 0;
        this.runAll();
        List<BlockPos> expected = ordered(LARGE).stream().filter(host.filter).toList();
        assertEquals(expected, host.placed);
        assertEquals(List.of("done " + expected.size()), host.reports);

        NotingHost nothing = this.submit(SMALL);
        nothing.filter = _ -> false;
        nothing.ticks = 1;
        this.runAll();
        assertEquals(0, nothing.edits);
        assertEquals(1, nothing.scheduled.size());
        assertEquals(List.of("unchanged"), nothing.reports);
    }

    /** The second one copies what the first one places. */
    @Test
    void aCloneOfADestinationWaitsForIt() {
        NotingHost first = this.submit(LARGE);
        BlockPos onwards = new BlockPos(0, 0, 200);
        BoundingBox destination = LARGE.moved(OFFSET.getX(), OFFSET.getY(), OFFSET.getZ());
        NotingHost second = this.submit(Level.OVERWORLD, destination, onwards, false);
        while (first.reports.isEmpty()) {
            assertTrue(this.edits.runNext());
            assertEquals(0, second.captures, "the source was copied before it was complete");
        }
        this.runAll();
        for (BlockPos pos : positions(LARGE)) {
            assertEquals(this.world.get(pos), this.world.get(pos.offset(OFFSET).offset(onwards)));
        }
    }

    /** The first one can't begin, and the second one would replace what it has to copy. */
    @Test
    void aCloneIntoASourceWaitsUntilThatIsCopied() {
        NotingHost first = this.submit(SMALL);
        first.sourceLoaded = false;
        BlockPos into = new BlockPos(SMALL.minX() - LARGE.minX(), 0, SMALL.minZ() - LARGE.minZ());
        NotingHost second = this.submit(Level.OVERWORLD, LARGE, into, false);
        NotingHost elsewhere = this.submit(Level.NETHER, LARGE, into, false);
        while (elsewhere.reports.isEmpty()) {
            assertTrue(this.edits.runNext());
        }
        assertFalse(this.edits.runNext());
        assertEquals(0, second.captures);

        first.sourceLoaded = true;
        this.runAll();
        assertEquals(List.of("done 8"), first.reports);
        for (BlockPos pos : positions(SMALL)) {
            assertEquals("original " + pos.toShortString(), this.world.get(pos.offset(OFFSET)));
        }
    }

    @Test
    void aCloneWaitsForAnEarlierFillOfItsSourceOrDestinationOnly() {
        Fill ofSource = this.fill(Level.OVERWORLD, SMALL, "filled");
        Fill ofDestination = this.fill(Level.OVERWORLD, LARGE.moved(OFFSET.getX(), OFFSET.getY(), OFFSET.getZ()),
                "filled");
        ofSource.loaded = false;
        ofDestination.loaded = false;
        NotingHost copiesTheFill = this.submit(SMALL);
        NotingHost replacesTheFill = this.submit(LARGE);
        NotingHost elsewhere = this.submit(Level.NETHER, LARGE, OFFSET, false);
        while (elsewhere.reports.isEmpty()) {
            assertTrue(this.edits.runNext(), "a clone in another dimension waits for the fills");
        }
        assertFalse(this.edits.runNext());
        assertEquals(0, copiesTheFill.captures + replacesTheFill.captures);

        ofSource.loaded = true;
        ofDestination.loaded = true;
        this.runAll();
        positions(SMALL).forEach(pos -> assertEquals("filled", this.world.get(pos.offset(OFFSET))));
        positions(LARGE).forEach(pos -> assertEquals(this.world.get(pos), this.world.get(pos.offset(OFFSET))));
    }

    /** What is copied may change as soon as the copy is made, and what is placed only at the end. */
    @Test
    void aLaterFillDoesNotOvertakeTheClone() {
        NotingHost host = this.submit(LARGE);
        host.sourceLoaded = false;
        Fill ofSource = this.fill(Level.OVERWORLD, LARGE, "filled");
        BoundingBox destination = LARGE.moved(OFFSET.getX(), OFFSET.getY(), OFFSET.getZ());
        Fill ofDestination = this.fill(Level.OVERWORLD, destination, "filled as well");
        assertFalse(this.edits.runNext(), "a fill went in front of the clone");

        host.sourceLoaded = true;
        while (host.reports.isEmpty()) {
            assertFalse(ofDestination.isEnded(), "the clone would undo the fill");
            if (!ofSource.isEnded()) {
                assertTrue(host.placed.isEmpty(), "the fill of the source waits although that is copied");
            }
            assertTrue(this.edits.runNext());
        }
        for (BlockPos pos : positions(LARGE)) {
            assertEquals("original " + pos.toShortString(), host.copy.get(pos));
            assertEquals("filled", this.world.get(pos));
        }
        this.runAll();
        positions(destination).forEach(pos -> assertEquals("filled as well", this.world.get(pos)));
    }

    /** Vanilla would do it at once, and the fill would then go over it. */
    @Test
    void onlyConflictingEditsAreInTheWayOfACloneInOnePiece() {
        BoundingBox elsewhere = SMALL.moved(50, 0, 0);
        assertFalse(this.requests.isInTheWay(Level.OVERWORLD, SMALL, Level.OVERWORLD, elsewhere, true));

        this.fill(Level.OVERWORLD, SMALL, "filled");
        assertTrue(this.requests.isInTheWay(Level.OVERWORLD, SMALL, Level.OVERWORLD, elsewhere, true));
        assertTrue(this.requests.isInTheWay(Level.OVERWORLD, SMALL, Level.NETHER, elsewhere, false));
        assertTrue(this.requests.isInTheWay(Level.NETHER, elsewhere, Level.OVERWORLD, SMALL, false));
        assertFalse(this.requests.isInTheWay(Level.NETHER, SMALL, Level.END, SMALL, true));
        assertFalse(this.requests.isInTheWay(Level.OVERWORLD, elsewhere, Level.NETHER, SMALL, true));
    }

    /** Both may read the same blocks, but a move also empties them. */
    @Test
    void aCloneThatHasYetToCopyIsInTheWayOfAMove() {
        NotingHost host = this.submit(SMALL);
        BoundingBox elsewhere = SMALL.moved(50, 0, 0);
        assertFalse(this.requests.isInTheWay(Level.OVERWORLD, SMALL, Level.NETHER, elsewhere, false));
        assertTrue(this.requests.isInTheWay(Level.OVERWORLD, SMALL, Level.NETHER, elsewhere, true));

        assertTrue(this.edits.runNext());
        assertEquals(1, host.captures);
        assertFalse(this.requests.isInTheWay(Level.OVERWORLD, SMALL, Level.NETHER, elsewhere, true));
    }

    @Test
    void stoppingKeepsTheOrderOfFillsAndClones() {
        this.fill(Level.OVERWORLD, SMALL, "first");
        this.submit(SMALL);
        this.fill(Level.OVERWORLD, SMALL, "second");
        this.edits.close();
        for (BlockPos pos : positions(SMALL)) {
            assertEquals("first", this.world.get(pos.offset(OFFSET)));
            assertEquals("second", this.world.get(pos));
        }
    }

    @Test
    void missingTerrainHoldsUpNobodyElse() {
        NotingHost waiting = this.submit(LARGE);
        waiting.loaded = pos -> pos.getX() < 0;
        NotingHost other = this.submit(SMALL);
        while (other.reports.isEmpty()) {
            assertTrue(this.edits.runNext(), "the loaded box waits as well");
        }
        while (this.edits.runNext()) {
            assertTrue(waiting.reports.isEmpty());
        }
        assertTrue(waiting.placed.size() < ordered(LARGE).size());

        waiting.loaded = _ -> true;
        this.runAll();
        assertEquals(ordered(LARGE), waiting.placed);
    }

    @Test
    void aFullQueueRefusesBeforeEditing() {
        for (int i = 0; i < CloneRequests.MAX_REQUESTS; i++) {
            this.submit(SMALL);
        }
        NotingHost refused = this.submit(Level.NETHER, LARGE, OFFSET, false);
        assertEquals(List.of("cancelled 0"), refused.reports);
        assertEquals(0, refused.edits + refused.captures);
        assertEquals(CloneRequests.MAX_REQUESTS, this.requests.size());
        this.runAll();
    }

    /** A button that was placed pressed must come out again. */
    @Test
    void aFailureKeepsTheTicksOfPlacedBlocksAndEndsOnlyItsClone() {
        NotingHost failing = this.submit(LARGE);
        failing.failAfter = 5;
        failing.ticks = 2;
        NotingHost other = this.submit(SMALL);
        this.runAll();
        assertEquals(List.of("cancelled 5"), failing.reports);
        assertEquals(List.of(0, 1), failing.scheduled);
        assertEquals(List.of("done 8"), other.reports);
    }

    @Test
    void anUnloadedLevelEndsItsClone() {
        NotingHost host = this.submit(Level.NETHER, LARGE, OFFSET, false);
        this.runUntilPlaced(host);
        int placed = host.placed.size();
        host.gone = true;
        this.runAll();
        assertEquals(List.of("cancelled " + placed), host.reports);
    }

    @Test
    void stoppingFinishesWhatHasItsTerrain() {
        NotingHost complete = this.submit(LARGE);
        NotingHost missing = this.submit(Level.NETHER, SMALL, OFFSET, false);
        missing.sourceLoaded = false;
        this.edits.close();
        this.edits.close();

        assertEquals(List.of("done " + ordered(LARGE).size()), complete.reports);
        assertEquals(List.of("cancelled 0"), missing.reports);
        assertEquals(0, this.requests.size());
    }

    @Test
    void aCrashLeavesTheLevelsAlone() {
        NotingHost host = this.submit(LARGE);
        this.runUntilPlaced(host);
        int edits = host.edits;
        this.edits.abandon();
        this.edits.close();
        assertEquals(edits, host.edits);
        assertTrue(host.reports.isEmpty());
        assertNull(this.world.blocks.get(ordered(LARGE).getLast().offset(OFFSET)));
    }
}
