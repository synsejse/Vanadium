package com.synsenetwork.vanadium.navigation;

import com.synsenetwork.vanadium.tick.TickThread;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * What a search for a path on land notes: the floor level and the path type of the blocks it looks at, each of which it
 * asks for many times, and its nodes. Each thread keeps one, so that a search allocates nothing and finds its tables in
 * the core's cache: {@link #borrow} it before the search and {@link #release} it after. Its fields are the thread's
 * alone.
 *
 * <p>An entry is only valid if it has the current generation, so that the next search counts up instead of clearing the
 * tables. In the first two a block takes the place of another with the same slot; the nodes' table grows instead.
 */
public final class WalkScratch {
    private static final int FLOOR_SLOTS = 1024;
    private static final int TYPE_SLOTS = 2048;
    private static final int INITIAL_NODE_SLOTS = 2048;
    private static final int INITIAL_POOL = 1024;

    /** Nodes of a larger search are left to the garbage collector. */
    private static final int MAX_POOL = 4096;

    private static final ThreadLocal<WalkScratch> LOCAL = ThreadLocal.withInitial(WalkScratch::new);

    /** Keeps the counters below off the cache line of whatever lies before this, which may be another thread's. */
    @SuppressWarnings("unused")
    private long pad0, pad1, pad2, pad3, pad4, pad5, pad6, pad7;

    private boolean inUse;
    int generation = 1;

    /** By {@link #floorSlot}. */
    final int[] floorGenerations = new int[FLOOR_SLOTS];
    private final long[] floorPositions = new long[FLOOR_SLOTS];
    private final double[] floorLevels = new double[FLOOR_SLOTS];

    /** By {@link #typeSlot}. */
    final int[] typeGenerations = new int[TYPE_SLOTS];
    private final long[] typePositions = new long[TYPE_SLOTS];
    private final @Nullable PathType[] types = new PathType[TYPE_SLOTS];

    /** A hash table with open addressing, at most half full. */
    int[] nodeGenerations = new int[INITIAL_NODE_SLOTS];
    private int[] nodeHashes = new int[INITIAL_NODE_SLOTS];
    private @Nullable Node[] nodes = new Node[INITIAL_NODE_SLOTS];
    int nodeCount;

    /** Nodes of earlier searches, of which this one has used the first {@link #nodeCount}. */
    @Nullable Node[] pool = new Node[INITIAL_POOL];

    /** Only tests make one: a search borrows its thread's. */
    WalkScratch() {
    }

    /** This thread's, or a new one for a search within a search. */
    public static WalkScratch borrow() {
        WalkScratch scratch;
        if (Thread.currentThread() instanceof TickThread worker) {
            if (worker.walkScratch == null) {
                worker.walkScratch = new WalkScratch();
            }
            scratch = (WalkScratch) worker.walkScratch;
        } else {
            scratch = LOCAL.get();
        }

        if (scratch.inUse) {
            return new WalkScratch();
        }

        scratch.inUse = true;
        scratch.forget();
        return scratch;
    }

    public void release() {
        this.inUse = false;
    }

    /** For tests. */
    boolean isInUse() {
        return this.inUse;
    }

    /** Before the next search. */
    void forget() {
        this.generation++;
        if (this.generation == 0) {
            Arrays.fill(this.floorGenerations, 0);
            Arrays.fill(this.typeGenerations, 0);
            Arrays.fill(this.nodeGenerations, 0);
            this.generation = 1;
        }
        this.nodeCount = 0;
    }

    /** The noted floor level at a block, or NaN if there is none. */
    public double floorLevel(int x, int y, int z) {
        int slot = floorSlot(x, y, z);
        return this.floorGenerations[slot] == this.generation && this.floorPositions[slot] == BlockPos.asLong(x, y, z)
                ? this.floorLevels[slot] : Double.NaN;
    }

    public void noteFloorLevel(int x, int y, int z, double level) {
        int slot = floorSlot(x, y, z);
        this.floorGenerations[slot] = this.generation;
        this.floorPositions[slot] = BlockPos.asLong(x, y, z);
        this.floorLevels[slot] = level;
    }

    /** The noted path type of the mob at a block, or null if there is none. */
    public @Nullable PathType pathType(int x, int y, int z) {
        int slot = typeSlot(x, y, z);
        return this.typeGenerations[slot] == this.generation && this.typePositions[slot] == BlockPos.asLong(x, y, z)
                ? this.types[slot] : null;
    }

    public void notePathType(int x, int y, int z, PathType type) {
        int slot = typeSlot(x, y, z);
        this.typeGenerations[slot] = this.generation;
        this.typePositions[slot] = BlockPos.asLong(x, y, z);
        this.types[slot] = type;
    }

    /** {@code NodeEvaluator.getNode}: the search's node for a block. The next search uses it again. */
    public Node node(int x, int y, int z) {
        int hash = Node.createHash(x, y, z);
        int slot = this.nodeSlot(hash);
        if (this.nodeGenerations[slot] == this.generation) {
            return this.nodes[slot];
        }

        if (this.nodeCount == this.nodes.length / 2) {
            this.growNodeTable();
            slot = this.nodeSlot(hash);
        }
        Node node = this.takeNode(x, y, z, hash);
        this.nodeGenerations[slot] = this.generation;
        this.nodeHashes[slot] = hash;
        this.nodes[slot] = node;
        this.nodeCount++;
        return node;
    }

    /** The slot of the node with this hash, or the free one where it belongs. */
    private int nodeSlot(int hash) {
        int[] generations = this.nodeGenerations;
        int mask = generations.length - 1;
        int slot = HashCommon.mix(hash) & mask;
        while (generations[slot] == this.generation && this.nodeHashes[slot] != hash) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private void growNodeTable() {
        int[] generations = this.nodeGenerations;
        int[] hashes = this.nodeHashes;
        Node[] nodes = this.nodes;
        this.nodeGenerations = new int[generations.length * 2];
        this.nodeHashes = new int[hashes.length * 2];
        this.nodes = new Node[nodes.length * 2];
        for (int i = 0; i < generations.length; i++) {
            if (generations[i] != this.generation) {
                continue;
            }

            int slot = this.nodeSlot(hashes[i]);
            this.nodeGenerations[slot] = this.generation;
            this.nodeHashes[slot] = hashes[i];
            this.nodes[slot] = nodes[i];
        }
    }

    /** The pool's next node, which is created if there is none yet. */
    private Node takeNode(int x, int y, int z, int hash) {
        int index = this.nodeCount;
        if (index < this.pool.length && this.pool[index] instanceof NodeAccess used) {
            used.vanadium$reset(x, y, z, hash);
            return this.pool[index];
        }

        Node node = new Node(x, y, z);
        if (index < MAX_POOL) {
            if (index == this.pool.length) {
                this.pool = Arrays.copyOf(this.pool, index * 2);
            }
            this.pool[index] = node;
        }
        return node;
    }

    private static int floorSlot(int x, int y, int z) {
        return (((x & 31) | ((z & 31) << 5)) ^ ((y & 7) << 7)) & (FLOOR_SLOTS - 1);
    }

    private static int typeSlot(int x, int y, int z) {
        return (((x & 31) | ((z & 31) << 5) | ((y & 1) << 10)) ^ (((y >> 1) & 7) << 7)) & (TYPE_SLOTS - 1);
    }
}
