package com.synsenetwork.vanadium.interest;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * That an {@link InterestIndex} leaves out only pairs for which vanilla's test would change nothing, and that it does
 * leave out a crowd.
 */
final class InterestIndexTest {
    /** In blocks, as vanilla's for animals and for arrows. */
    private static final int WIDE = 160;
    private static final int NARROW = 64;

    private static final int CROWD = 100;

    private final InterestIndex index = new InterestIndex();
    private final List<TestTracker> trackers = new ArrayList<>();

    /** What the server does when a player moves, compared with a test of every pair. */
    private int look(TestViewer viewer) {
        List<InterestMember> asked = this.index.unsettled(viewer);
        Set<InterestMember> members = Set.copyOf(asked);
        assertEquals(asked.size(), members.size(), "an entity is asked twice");
        for (TestTracker tracker : this.trackers) {
            assertTrue(members.contains(tracker.member) || tracker.shouldBeSeenBy(viewer) == tracker.isSeenBy(viewer),
                    () -> "an entity at " + tracker.x + ", " + tracker.z + " was left out for a player at "
                            + viewer.x + ", " + viewer.z);
        }

        for (InterestMember member : asked) {
            ((TestTracker) member.tracker()).update(viewer);
        }
        Set<InterestMember> seen = this.trackers.stream().filter(tracker -> tracker.isSeenBy(viewer))
                .map(tracker -> tracker.member).collect(Collectors.toSet());
        assertEquals(seen, Set.copyOf(this.index.seenBy(viewer)));
        return asked.size();
    }

    private TestTracker add(TestTracker tracker) {
        this.trackers.add(tracker);
        tracker.addTo(this.index);
        return tracker;
    }

    /** In the chunk -1, -1. */
    private void addCrowd() {
        for (int i = 0; i < CROWD; i++) {
            this.add(TestTracker.shownToAll(WIDE, -16 + i % 10, -16 + i / 10.0));
        }
    }

    @Test
    void asksNothingAboutACrowdThatIsSeen() {
        this.addCrowd();
        TestViewer viewer = new TestViewer(0.5, 0.5);
        assertEquals(CROWD, this.look(viewer));

        for (int i = 0; i < 50; i++) {
            viewer.x += 0.3;
            assertEquals(0, this.look(viewer));
        }
        assertEquals(new InterestProgress(51, 51 * CROWD, CROWD), this.index.progress());
    }

    @Test
    void asksNothingAboutACrowdThatIsFarAway() {
        this.addCrowd();
        TestViewer viewer = new TestViewer(200, 0);
        assertEquals(0, this.look(viewer));

        viewer.x = 50;
        assertEquals(CROWD, this.look(viewer));
        viewer.x = 200;
        assertEquals(CROWD, this.look(viewer), "the client still has the crowd");
        assertEquals(0, this.look(viewer));
    }

    @Test
    void asksOnlyAboutTheNewOneOfAnotherChunk() {
        this.addCrowd();
        TestViewer viewer = new TestViewer(0, 0);
        this.look(viewer);

        TestTracker late = this.add(TestTracker.shownToAll(WIDE, 1, 1));
        assertEquals(1, this.look(viewer));
        assertTrue(late.isSeenBy(viewer));
    }

    /** Above and below are other sections of the same chunk, which vanilla's tracker compares, too. */
    @Test
    void tellsTheTrackerOfEachSectionAlsoWithinTheChunk() {
        TestTracker entity = this.add(TestTracker.shownToAll(WIDE, -1, -1));
        assertEquals(0, entity.sectionChanges, "a new tracker knows its section");

        entity.moveTo(0, -1);
        assertEquals(1, entity.sectionChanges);
        entity.moveTo(0, -1);
        assertEquals(2, entity.sectionChanges);
    }

    @Test
    void waitsForTheChunk() {
        this.addCrowd();
        TestViewer viewer = new TestViewer(0, 0);
        viewer.missing.add(ChunkPos.pack(-1, -1));
        assertEquals(0, this.look(viewer));

        viewer.missing.clear();
        assertEquals(CROWD, this.look(viewer));

        viewer.missing.add(ChunkPos.pack(-1, -1));
        assertEquals(CROWD, this.look(viewer));
        assertTrue(this.index.seenBy(viewer).isEmpty());
    }

    @Test
    void followsMovesBeforeTheNextTick() {
        this.addCrowd();
        TestViewer near = new TestViewer(0, 0);
        TestViewer far = new TestViewer(500, 0);
        this.look(near);
        this.look(far);

        TestTracker moved = this.trackers.getFirst();
        moved.moveTo(499, 0);
        assertEquals(1, this.look(near), "only the one that left");
        assertEquals(1, this.look(far));
        assertFalse(moved.isSeenBy(near));
        assertTrue(moved.isSeenBy(far));
        assertEquals(0, this.look(near));
    }

    /** It moves without leaving its chunk, so nobody hears of it. */
    @Test
    void asksAgainAboutAChunkOnTheBorder() {
        TestTracker entity = this.add(TestTracker.shownToAll(WIDE, 90, 0));
        TestViewer viewer = new TestViewer(0, 0);
        this.look(viewer);
        assertTrue(entity.isSeenBy(viewer));

        entity.x = 95.99;
        entity.z = 15;
        this.look(viewer);
        assertFalse(entity.isSeenBy(viewer));
    }

    @Test
    void followsRangesOfPassengers() {
        TestTracker vehicle = this.add(TestTracker.shownToAll(NARROW, 80, 0));
        this.add(TestTracker.shownToAll(NARROW, 80, 1));
        TestViewer viewer = new TestViewer(0, 0);
        assertEquals(0, this.look(viewer));

        vehicle.member.setRange(WIDE);
        this.look(viewer);
        assertTrue(vehicle.isSeenBy(viewer));
        vehicle.member.setRange(NARROW);
        this.look(viewer);
        assertFalse(vehicle.isSeenBy(viewer));
    }

    @Test
    void readsTheSettingsEachTime() {
        this.addCrowd();
        TestViewer viewer = new TestViewer(60, 0);
        this.look(viewer);
        assertEquals(CROWD, this.index.seenBy(viewer).size());

        viewer.viewBlocks = 32;
        this.look(viewer);
        assertTrue(this.index.seenBy(viewer).isEmpty());

        viewer.viewBlocks = 96;
        viewer.percent = 20;
        assertEquals(0, this.look(viewer));
        viewer.percent = 100;
        this.look(viewer);
        assertEquals(CROWD, this.index.seenBy(viewer).size());
    }

    /** A player becomes a spectator, or a mod's entity changes its mind. */
    @Test
    void alwaysAsksSelectiveEntities() {
        this.addCrowd();
        TestTracker other = this.add(TestTracker.selective(WIDE, -1, -1));
        TestViewer viewer = new TestViewer(0, 0);
        this.look(viewer);
        assertEquals(1, this.look(viewer), "the crowd in the same chunk is asked as well");
        assertTrue(other.isSeenBy(viewer));

        other.isHidden = true;
        this.look(viewer);
        assertFalse(other.isSeenBy(viewer));
        viewer.isStranger = false;
        this.look(viewer);
        assertTrue(other.isSeenBy(viewer));

        viewer.x = 500;
        this.look(viewer);
        assertEquals(0, this.look(viewer));
    }

    @Test
    void forgetsWhoIsGone() {
        this.addCrowd();
        TestViewer viewer = new TestViewer(0, 0);
        this.look(viewer);

        TestTracker removed = this.trackers.removeFirst();
        this.index.remove(removed.member);
        assertEquals(CROWD - 1, this.index.size());
        assertEquals(CROWD - 1, this.index.seenBy(viewer).size());
        assertEquals(0, this.look(viewer));
        assertThrows(IllegalStateException.class, () -> this.index.remove(removed.member));
        assertThrows(IllegalStateException.class, () -> removed.member.moveTo(0, 0));

        // The same tracker never comes back in vanilla, but its clients would be counted.
        this.trackers.add(removed);
        removed.addTo(this.index);
        assertEquals(CROWD, this.index.seenBy(viewer).size());
        assertThrows(IllegalStateException.class, () -> removed.addTo(this.index));
    }

    /** With so many chunks that a look doesn't go through all of them, and a player who leaves all that they saw. */
    @Test
    void findsWhatIsSeenAmongManyChunks() {
        for (int chunkX = -30; chunkX < 30; chunkX++) {
            for (int chunkZ = -30; chunkZ < 30; chunkZ++) {
                this.add(TestTracker.shownToAll(WIDE, chunkX * 16 + 15.99, chunkZ * 16));
            }
        }

        TestViewer viewer = new TestViewer(-200, -200);
        this.look(viewer);
        int asked = this.look(viewer);
        assertTrue(asked < 100, () -> asked + " were asked, and only those on the border should be");
        viewer.x = 300;
        this.look(viewer);
        viewer.x = 5000;
        this.look(viewer);
        assertTrue(this.index.seenBy(viewer).isEmpty());
        assertEquals(0, this.look(viewer));
    }

    /** Each look checks itself against the test of every pair. */
    @Test
    void neverLeavesOutAChange() {
        for (long seed = 0; seed < 20; seed++) {
            InterestIndexTest world = new InterestIndexTest();
            world.change(new SplittableRandom(seed));
            assertTrue(world.index.progress().asked() < world.index.progress().pairs(), "nothing was left out");
        }
    }

    private void change(SplittableRandom random) {
        int width = random.nextInt(100, 1000);
        List<TestViewer> viewers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            viewers.add(new TestViewer(coordinate(random, width), coordinate(random, width)));
        }

        for (int step = 0; step < 2000; step++) {
            TestViewer viewer = viewers.get(random.nextInt(viewers.size()));
            TestTracker tracker = this.trackers.isEmpty() ? null
                    : this.trackers.get(random.nextInt(this.trackers.size()));
            int choice = tracker == null ? 0 : random.nextInt(12);
            switch (choice) {
                case 0, 1 -> {
                    int range = random.nextBoolean() ? WIDE : NARROW;
                    double x = coordinate(random, width);
                    double z = coordinate(random, width);
                    this.add(random.nextInt(8) == 0 ? TestTracker.selective(range, x, z)
                            : TestTracker.shownToAll(range, x, z));
                }
                case 2 -> {
                    this.trackers.remove(tracker);
                    this.index.remove(tracker.member);
                }
                case 3, 4 -> tracker.moveTo(tracker.x + random.nextDouble(-9, 9), tracker.z + random.nextDouble(-9, 9));
                case 5 -> tracker.moveTo(coordinate(random, width), coordinate(random, width));
                case 6 -> tracker.member.setRange(random.nextBoolean() ? WIDE : NARROW);
                // A tick tests all players for an entity that has changed its section.
                case 7 -> viewers.forEach(tracker::update);
                case 8 -> {
                    viewer.viewBlocks = random.nextInt(2, 9) * 16;
                    viewer.percent = random.nextInt(50, 201);
                }
                case 9 -> {
                    long chunk = ChunkPos.pack(tracker.chunkX(), tracker.chunkZ());
                    if (!viewer.missing.remove(chunk)) {
                        viewer.missing.add(chunk);
                    }
                }
                case 10 -> {
                    viewer.x = coordinate(random, width);
                    viewer.isStranger = !viewer.isStranger;
                }
                default -> {
                    if (!tracker.member.isShownToAll()) {
                        tracker.isHidden = !tracker.isHidden;
                    }
                    viewer.z += random.nextDouble(-1, 1);
                }
            }
            this.look(viewer);
        }
    }

    /** Often on a block's edge, where the distance to a chunk is the one to an entity. */
    private static double coordinate(SplittableRandom random, int width) {
        double coordinate = random.nextDouble(-width, width);
        return random.nextBoolean() ? Math.floor(coordinate) : coordinate;
    }
}
