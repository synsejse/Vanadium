package com.synsenetwork.vanadium.navigation;

import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PathfindingFastPathTest {
    /** A node with what the mixin adds to vanilla's: it notes what it was reset to. */
    private static final class ResettableNode extends Node implements NodeAccess {
        private int resetX;
        private int resetY;
        private int resetZ;
        private int resetHash;
        private int resets;

        private ResettableNode() {
            super(0, 0, 0);
        }

        @Override
        public void vanadium$reset(int x, int y, int z, int hash) {
            this.resetX = x;
            this.resetY = y;
            this.resetZ = z;
            this.resetHash = hash;
            this.heapIdx = -1;
            this.closed = false;
            this.type = PathType.BLOCKED;
            this.resets++;
        }
    }

    @Test
    void walkScratchBorrowsReusesAndHandlesReentrancy() {
        WalkScratch first = WalkScratch.borrow();
        assertTrue(first.isInUse());
        int generation = first.generation;
        // Reentrant borrow on the same thread gets a distinct unpooled instance.
        WalkScratch nested = WalkScratch.borrow();
        assertNotSame(first, nested);
        assertFalse(nested.isInUse());
        nested.release();
        assertTrue(first.isInUse(), "releasing a nested scratch must not release the outer thread-local scratch");

        first.release();
        assertFalse(first.isInUse());
        WalkScratch reused = WalkScratch.borrow();
        assertSame(first, reused);
        assertEquals(generation + 1, reused.generation);
        reused.release();
    }

    @Test
    void walkScratchGenerationWrapClearsStamps() {
        WalkScratch scratch = new WalkScratch();
        scratch.floorGenerations[0] = -1;
        scratch.typeGenerations[0] = -1;
        scratch.nodeGenerations[0] = -1;
        scratch.generation = -1;
        scratch.forget();
        assertEquals(1, scratch.generation);
        assertEquals(0, scratch.floorGenerations[0]);
        assertEquals(0, scratch.typeGenerations[0]);
        assertEquals(0, scratch.nodeGenerations[0]);
        assertEquals(0, scratch.nodeCount);
    }

    @Test
    void nodeTableHandlesDuplicatesGrowthAndReset() {
        WalkScratch scratch = new WalkScratch();
        scratch.forget();

        // Insert > 1024 distinct coordinates to exercise open-addressed table growth and pool growth.
        List<Node> created = new ArrayList<>(1500);
        for (int i = 0; i < 1500; i++) {
            int x = i % 40 - 20;
            int y = 64 + i / 40 % 4;
            int z = i / 160 - 5;
            Node node = scratch.node(x, y, z);
            assertEquals(x, node.x);
            assertEquals(y, node.y);
            assertEquals(z, node.z);
            assertSame(node, scratch.node(x, y, z),
                    "lookup must return identical Node for (" + x + "," + y + "," + z + ")");
            created.add(node);
        }
        assertEquals(1500, scratch.nodeCount);
        assertTrue(scratch.nodeGenerations.length >= 4096, "table should have doubled past initial 2048");
        // Verify all earlier nodes remain retrievable after rehash.
        for (Node node : created) {
            assertSame(node, scratch.node(node.x, node.y, node.z));
        }

        // Next generation clears all prior entries in O(1).
        scratch.forget();
        assertEquals(0, scratch.nodeCount);
        // With NodeAccess implemented (test stub), pooled slots reset in place without allocating.
        ResettableNode stub = new ResettableNode();
        scratch.pool[0] = stub;
        Node reused = scratch.node(12, 70, -5);
        assertSame(stub, reused);
        assertEquals(1, stub.resets);
        assertEquals(12, stub.resetX);
        assertEquals(70, stub.resetY);
        assertEquals(-5, stub.resetZ);
        assertEquals(Node.createHash(12, 70, -5), stub.resetHash);
    }
}
