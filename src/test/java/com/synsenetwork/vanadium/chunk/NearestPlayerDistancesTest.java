package com.synsenetwork.vanadium.chunk;

import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class NearestPlayerDistancesTest {
    private static final int RANGE = 8;
    private static final int FAR = 10;
    private static final int SIDE = 2 * RANGE + 1;
    private static final int AREA = SIDE * SIDE;

    /** How many are in a chunk. */
    private final Map<Long, Integer> players = new HashMap<>();
    private final ConcurrentLongByteMap levels = new ConcurrentLongByteMap();
    private final NearestPlayerDistances distances;
    private int writes;
    private int range = RANGE;

    NearestPlayerDistancesTest() {
        this.levels.defaultReturnValue((byte) FAR);
        this.distances = new NearestPlayerDistances(this.levels, RANGE, this::write);
    }

    private void write(long chunk, int distance) {
        this.writes++;
        if (distance == FAR) {
            this.levels.remove(chunk);
        } else {
            this.levels.put(chunk, (byte) distance);
        }
    }

    @Test
    void wanderingPlayersKeepExactDistances() {
        SplittableRandom random = new SplittableRandom(5);
        for (int step = 0; step < 2_000; step++) {
            // From nobody to a crowd and back, around the origin, so that coordinates change their sign.
            double coming = step / 250 % 2 == 0 ? 0.65 : 0.35;
            int moves = random.nextInt(1, 4);
            for (int i = 0; i < moves; i++) {
                if (this.players.isEmpty() || random.nextDouble() < coming) {
                    this.enter(random.nextInt(-14, 15), random.nextInt(-14, 15));
                } else {
                    List<Long> occupied = this.players.keySet().stream().sorted().toList();
                    this.leave(occupied.get(random.nextInt(occupied.size())));
                }
            }
            this.update();
            this.check("after step " + step);
        }

        for (long chunk : List.copyOf(this.players.keySet())) {
            int count = this.players.get(chunk);
            for (int i = 0; i < count; i++) {
                this.leave(chunk);
            }
        }
        this.update();
        assertTrue(this.levels.isEmpty());
    }

    private void enter(int x, int z) {
        long chunk = ChunkPos.pack(x, z);
        if (this.players.merge(chunk, 1, Integer::sum) == 1) {
            this.distances.change(chunk);
        }
    }

    private void leave(long chunk) {
        if (this.players.merge(chunk, -1, Integer::sum) == 0) {
            this.players.remove(chunk);
            this.distances.change(chunk);
        }
    }

    private void update() {
        this.distances.update(this.players::containsKey);
    }

    private void check(String message) {
        Map<Long, Integer> actual = new HashMap<>();
        this.levels.forEach((chunk, distance) -> actual.put(chunk, (int) distance));
        assertEquals(this.expected(), actual, message);
    }

    private Map<Long, Integer> expected() {
        Map<Long, Integer> expected = new HashMap<>();
        for (long chunk : this.players.keySet()) {
            for (int dx = -this.range; dx <= this.range; dx++) {
                for (int dz = -this.range; dz <= this.range; dz++) {
                    long at = ChunkPos.pack(ChunkPos.getX(chunk) + dx, ChunkPos.getZ(chunk) + dz);
                    expected.merge(at, Math.max(Math.abs(dx), Math.abs(dz)), Math::min);
                }
            }
        }
        return expected;
    }

    @Test
    void aStepOfALonePlayerWritesNothingTwice() {
        this.enter(0, 0);
        this.update();
        assertEquals(AREA, this.writes);
        this.writes = 0;
        this.enter(1, 0);
        this.leave(ChunkPos.pack(0, 0));
        this.update();
        this.check("after the step");
        // The column in the middle is as far from the new chunk as from the old one, and a column is new.
        assertTrue(this.writes <= AREA + SIDE, this.writes + " writes");
    }

    @Test
    void aStepWithinACrowdWritesNothing() {
        for (int x = -1; x <= 2; x++) {
            for (int z = -1; z <= 1; z++) {
                this.enter(x, z);
            }
        }
        this.enter(0, 0);
        this.update();
        this.writes = 0;
        this.enter(1, 0);
        this.leave(ChunkPos.pack(0, 0));
        assertFalse(this.distances.hasChanges());
        this.update();
        assertEquals(0, this.writes);
    }

    @Test
    void whoComesAndGoesBetweenTwoUpdatesLeavesNoTrace() {
        this.enter(3, 3);
        this.leave(ChunkPos.pack(3, 3));
        assertTrue(this.distances.hasChanges());
        this.update();
        assertEquals(0, this.writes);
        assertFalse(this.distances.hasChanges());
    }

    @Test
    void theRangeCanChange() {
        this.enter(0, 0);
        this.enter(5, 2);
        this.update();
        // Nothing lies beyond what it was made for.
        for (int next : new int[]{2, 7, 0, RANGE + 20}) {
            this.range = Math.min(next, RANGE);
            this.distances.setRange(next);
            this.check("with range " + next);
        }
        this.enter(-4, 0);
        this.range = 3;
        this.distances.setRange(3);
        this.update();
        this.check("after a change that was still due");
    }
}
