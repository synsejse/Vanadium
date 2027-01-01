package com.synsenetwork.vanadium.interest;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That an {@link InterestIndex} finds the entities of a chunk that was sent, and nothing else of the level. */
final class SentChunkInterestTest {
    /** In blocks. */
    private static final int RANGE = 160;

    private final InterestIndex index = new InterestIndex();

    private TestTracker add(TestTracker tracker) {
        tracker.addTo(this.index);
        return tracker;
    }

    private List<InterestMember> membersInChunk(int chunkX, int chunkZ) {
        List<InterestMember> members = new ArrayList<>();
        this.index.addInChunk(ChunkPos.pack(chunkX, chunkZ), members);
        return members;
    }

    /** What the server does for each chunk of a batch. */
    private void send(TestViewer viewer, int chunkX, int chunkZ) {
        viewer.missing.remove(ChunkPos.pack(chunkX, chunkZ));
        for (InterestMember member : this.membersInChunk(chunkX, chunkZ)) {
            ((TestTracker) member.tracker()).update(viewer);
        }
    }

    @Test
    void findsBothKindsInTheChunkAlone() {
        TestTracker cow = this.add(TestTracker.shownToAll(RANGE, -1, -16));
        TestTracker player = this.add(TestTracker.selective(RANGE, -16, -0.5));
        this.add(TestTracker.shownToAll(RANGE, 0, -1));
        this.add(TestTracker.shownToAll(RANGE, -1, 0));
        this.add(TestTracker.shownToAll(RANGE, -16.5, -1));

        List<InterestMember> found = this.membersInChunk(-1, -1);
        assertEquals(2, found.size());
        assertEquals(Set.of(cow.member, player.member), Set.copyOf(found));
        assertTrue(this.membersInChunk(5, 5).isEmpty());
    }

    @Test
    void followsMovesAndRemovals() {
        TestTracker moved = this.add(TestTracker.shownToAll(RANGE, 1, 1));
        TestTracker removed = this.add(TestTracker.shownToAll(RANGE, 2, 2));
        moved.moveTo(-1, 1);
        this.index.remove(removed.member);

        assertTrue(this.membersInChunk(0, 0).isEmpty());
        assertEquals(List.of(moved.member), this.membersInChunk(-1, 0));
    }

    /** The viewer's last look was before the chunks came, and there is no other. */
    @Test
    void showsEachChunkToAViewerWhoStandsStill() {
        TestTracker first = this.add(TestTracker.shownToAll(RANGE, 1, 1));
        TestTracker second = this.add(TestTracker.shownToAll(RANGE, 20, 1));
        TestTracker outOfSight = this.add(TestTracker.shownToAll(RANGE, 21, 1));
        outOfSight.member.setRange(1);
        TestViewer viewer = new TestViewer(0, 0);
        viewer.missing.add(ChunkPos.pack(0, 0));
        viewer.missing.add(ChunkPos.pack(1, 0));
        assertTrue(this.index.unsettled(viewer).isEmpty());
        InterestProgress before = this.index.progress();

        this.send(viewer, 0, 0);
        assertTrue(first.isSeenBy(viewer));
        assertFalse(second.isSeenBy(viewer), "its chunk is still missing");
        this.send(viewer, 1, 0);
        assertTrue(second.isSeenBy(viewer));
        assertFalse(outOfSight.isSeenBy(viewer));
        assertEquals(before, this.index.progress(), "a sent chunk is no look at the level");
    }

    /** The index throws if an entity is counted once more or less than the client has it. */
    @Test
    void countsAnEntityOnceWhenItsChunkIsSentAgain() {
        TestTracker entity = this.add(TestTracker.shownToAll(RANGE, 1, 1));
        TestViewer viewer = new TestViewer(0, 0);
        this.send(viewer, 0, 0);
        this.send(viewer, 0, 0);
        assertEquals(List.of(entity.member), this.index.seenBy(viewer));
        assertTrue(this.index.unsettled(viewer).isEmpty(), "the next move doesn't test it again");

        this.index.remove(entity.member);
        assertTrue(this.index.seenBy(viewer).isEmpty());
    }
}
