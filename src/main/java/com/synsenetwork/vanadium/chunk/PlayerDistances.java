package com.synsenetwork.vanadium.chunk;

import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;

import java.util.function.LongPredicate;

/**
 * How many chunks away the nearest player is, for every chunk within the range of one. Vanilla keeps these distances
 * with a general graph propagation, which visits the eight neighbours of every chunk that changes; around a player they
 * are just rings. The chunks that have a certain player as the nearest one reach that player without a gap, so the
 * first ring without such a chunk ends the work: in a crowd a player's step costs next to nothing.
 *
 * <p>The map holds what is known, its default value for all other chunks, and changes only through {@link Write}. It
 * may be read at any time; the rest holds this object's monitor.
 */
public final class PlayerDistances {
    /** Sets a chunk's distance; the map's default value forgets it. */
    @FunctionalInterface
    public interface Write {
        void set(long chunk, int distance);
    }

    private final Long2ByteMap distances;
    private final Write write;

    /** The largest range. */
    private final int farthest;
    private int range;

    /** The distance of all chunks beyond the range. */
    private final int far;

    /** The chunks with a player, as of the last {@link #update}. */
    private final LongOpenHashSet occupied = new LongOpenHashSet();
    private final LongOpenHashSet changed = new LongOpenHashSet();

    /** Only for {@link #leave}: the players near enough to take over a chunk. */
    private final LongArrayList near = new LongArrayList();

    private volatile boolean hasChanges;

    /** The range is {@code farthest} at first. */
    public PlayerDistances(Long2ByteMap distances, int farthest, Write write) {
        this.distances = distances;
        this.write = write;
        this.farthest = farthest;
        this.range = farthest;
        this.far = distances.defaultReturnValue();
        if (farthest >= this.far) {
            throw new IllegalArgumentException("the distances' default value " + this.far + " is within the range "
                    + farthest);
        }
    }

    /** Whether an {@link #update} is due. Read by workers. */
    public boolean hasChanges() {
        return this.hasChanges;
    }

    /** The first player came into {@code chunk} or the last one left it. */
    public synchronized void change(long chunk) {
        this.changed.add(chunk);
        this.hasChanges = true;
    }

    /** Makes up for every {@link #change}; {@code hasPlayer} tells where the players are now. */
    public synchronized void update(LongPredicate hasPlayer) {
        // First those who came: a player's step to the next chunk then changes each distance at most once.
        LongIterator came = this.changed.iterator();
        while (came.hasNext()) {
            long chunk = came.nextLong();
            if (hasPlayer.test(chunk) && this.occupied.add(chunk)) {
                this.enter(chunk);
            }
        }
        LongIterator left = this.changed.iterator();
        while (left.hasNext()) {
            long chunk = left.nextLong();
            if (!hasPlayer.test(chunk) && this.occupied.remove(chunk)) {
                this.leave(chunk);
            }
        }
        this.changed.clear();
        this.hasChanges = false;
    }

    /** More than the largest range, which a server's simulation distance may be, is as much as that. */
    public synchronized void setRange(int chunks) {
        int next = Math.min(chunks, this.farthest);
        if (next == this.range) {
            return;
        }

        this.range = next;
        for (long chunk : this.distances.keySet().toLongArray()) {
            this.write.set(chunk, this.far);
        }
        LongIterator players = this.occupied.iterator();
        while (players.hasNext()) {
            this.enter(players.nextLong());
        }
    }

    private void enter(long chunk) {
        for (int ring = 0; ring <= this.range; ring++) {
            boolean nearer = false;
            for (int i = 0; i < ringSize(ring); i++) {
                long at = onRing(chunk, ring, i);
                if (this.distances.get(at) > ring) {
                    this.write.set(at, ring);
                    nearer = true;
                }
            }
            if (!nearer) {
                return;
            }
        }
    }

    private void leave(long chunk) {
        this.near.clear();
        LongIterator others = this.occupied.iterator();
        while (others.hasNext()) {
            long other = others.nextLong();
            if (distance(chunk, other) <= 2 * this.range) {
                this.near.add(other);
            }
        }

        for (int ring = 0; ring <= this.range; ring++) {
            boolean nearest = false;
            for (int i = 0; i < ringSize(ring); i++) {
                long at = onRing(chunk, ring, i);
                if (this.distances.get(at) != ring) {
                    continue;
                }

                nearest = true;
                int next = this.distanceToNear(at);
                if (next != ring) {
                    this.write.set(at, next);
                }
            }
            if (!nearest) {
                return;
            }
        }
    }

    private int distanceToNear(long chunk) {
        int least = Integer.MAX_VALUE;
        for (int i = 0; i < this.near.size(); i++) {
            least = Math.min(least, distance(chunk, this.near.getLong(i)));
        }
        return least <= this.range ? least : this.far;
    }

    private static int distance(long a, long b) {
        return Math.max(Math.abs(ChunkPos.getX(a) - ChunkPos.getX(b)), Math.abs(ChunkPos.getZ(a) - ChunkPos.getZ(b)));
    }

    /** How many chunks are {@code ring} chunks away from another. */
    private static int ringSize(int ring) {
        return ring == 0 ? 1 : 8 * ring;
    }

    /** One of the {@link #ringSize} chunks that are {@code ring} chunks away from {@code center}. */
    private static long onRing(long center, int ring, int index) {
        int x = ChunkPos.getX(center);
        int z = ChunkPos.getZ(center);
        // Two sides with their corners, chunk by chunk in turn, and then what is left of the others.
        int corners = 2 * (2 * ring + 1);
        if (index < corners) {
            return ChunkPos.pack(x - ring + index / 2, index % 2 == 0 ? z - ring : z + ring);
        }

        int rest = index - corners;
        return ChunkPos.pack(rest % 2 == 0 ? x - ring : x + ring, z - ring + 1 + rest / 2);
    }
}
