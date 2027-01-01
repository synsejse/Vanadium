package com.synsenetwork.vanadium.demand;

import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a turn works out from a request, across zero and with the chunks that an earlier plan has left. */
final class DemandRequestTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final int RADIUS = 3;
    private static final int SIDE = 2 * RADIUS + 1;
    private static final ChunkSquare WEST = new ChunkSquare(-1, -1, RADIUS);
    private static final ChunkSquare EAST = new ChunkSquare(0, -1, RADIUS);

    private static DemandChange plan(@Nullable ChunkSquare from, @Nullable ChunkSquare to) {
        return new DemandRequest(from, to, LongArrays.EMPTY_ARRAY, 0).plan();
    }

    private static LongOpenHashSet setOf(long[] chunks) {
        LongOpenHashSet set = new LongOpenHashSet(chunks);
        assertEquals(chunks.length, set.size(), "a chunk is there twice");
        return set;
    }

    private static void assertNearestFirst(ChunkSquare square, long[] order) {
        for (int i = 1; i < order.length; i++) {
            assertTrue(square.distanceTo(order[i - 1]) <= square.distanceTo(order[i]), "a farther chunk comes first");
        }
    }

    @Test
    void aStepAcrossZeroOnlyChangesTheEdges() {
        DemandChange change = plan(WEST, EAST);

        LongOpenHashSet entering = new LongOpenHashSet();
        LongOpenHashSet leaving = new LongOpenHashSet();
        for (int z = -1 - RADIUS; z <= -1 + RADIUS; z++) {
            entering.add(ChunkPos.pack(RADIUS, z));
            leaving.add(ChunkPos.pack(-1 - RADIUS, z));
        }
        assertEquals(entering, setOf(change.view().entering()));
        assertEquals(leaving, setOf(change.view().leaving()));
        assertEquals(entering, setOf(change.loadingOrder()));
    }

    @Test
    void aNewSquareLoadsFromItsCentre() {
        DemandChange change = plan(null, WEST);

        assertEquals(SIDE * SIDE, setOf(change.view().entering()).size());
        assertEquals(0, change.view().leaving().length);
        assertEquals(setOf(change.view().entering()), setOf(change.loadingOrder()));
        assertEquals(ChunkPos.pack(-1, -1), change.loadingOrder()[0]);
        assertNearestFirst(WEST, change.loadingOrder());
    }

    @Test
    void aFarSquareReplacesAllOfTheOldOne() {
        ChunkSquare far = new ChunkSquare(-1000, 1000, RADIUS);
        DemandChange change = plan(EAST, far);

        assertEquals(SIDE * SIDE, setOf(change.view().leaving()).size());
        assertEquals(SIDE * SIDE, setOf(change.view().entering()).size());
        for (long chunk : change.view().entering()) {
            assertTrue(far.contains(chunk) && !EAST.contains(chunk));
        }
    }

    @Test
    void anEndOnlyLeaves() {
        DemandChange change = plan(WEST, null);

        assertEquals(SIDE * SIDE, setOf(change.view().leaving()).size());
        assertEquals(0, change.view().entering().length);
        assertEquals(0, change.loadingOrder().length);
        assertEquals(0, change.spawn().entering().length);
        assertTrue(change.closeSpawn().leaving().length > 0);
    }

    /** They are sorted in again from the new centre, without those that it is too far from. */
    @Test
    void chunksWithoutATicketComeAlong() {
        long left = ChunkPos.pack(-1 - RADIUS, 0);
        long lookedAt = ChunkPos.pack(-1, -1);
        long near = ChunkPos.pack(0, 0);
        long far = ChunkPos.pack(-3, 2);
        DemandChange change = new DemandRequest(WEST, EAST, new long[]{lookedAt, left, far, near}, 1).plan();

        LongOpenHashSet expected = setOf(change.view().entering());
        expected.add(near);
        expected.add(far);
        assertEquals(expected, setOf(change.loadingOrder()));
        assertEquals(near, change.loadingOrder()[0]);
        assertNearestFirst(EAST, change.loadingOrder());
        assertFalse(setOf(change.loadingOrder()).contains(lookedAt));
    }

    @Test
    void theViewDistanceChangesNothingForSpawning() {
        DemandChange change = plan(WEST, WEST.withRadius(RADIUS + 1));

        assertEquals((SIDE + 2) * (SIDE + 2) - SIDE * SIDE, change.view().entering().length);
        assertArrayEquals(LongArrays.EMPTY_ARRAY, change.spawn().entering());
        assertArrayEquals(LongArrays.EMPTY_ARRAY, change.closeSpawn().leaving());
    }

    @Test
    void squaresOverlapUpToTheirEdges() {
        assertTrue(WEST.overlaps(new ChunkSquare(-1 - 2 * RADIUS, 5, RADIUS)));
        assertFalse(WEST.overlaps(new ChunkSquare(-2 - 2 * RADIUS, -1, RADIUS)));
        assertFalse(WEST.overlaps(new ChunkSquare(-1, 2 * RADIUS, RADIUS)));
    }
}
