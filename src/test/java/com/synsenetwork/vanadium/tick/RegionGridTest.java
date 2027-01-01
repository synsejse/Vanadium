package com.synsenetwork.vanadium.tick;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RegionGridTest {
    /** A chunk's position. */
    private record Chunk(int x, int z) {
    }

    /** Knows where it was queued, and as which one. */
    private record Task(Chunk chunk, int seq) implements Runnable {
        @Override
        public void run() {
        }
    }

    @Test
    void heavyWorkSplitsToSingleChunksAndLightWorkStaysMerged() {
        RegionGrid grid = new RegionGrid(Stage.CHUNK);
        fill(grid, square(0, 0, 32), _ -> 1);
        assertEquals(1024, grid.plan(300, 2).size(), "1024 tasks over 300 participants split to single chunks");
        grid.endTick();
        fill(grid, square(0, 0, 32), _ -> 1);
        List<Region> merged = grid.plan(1, 2);
        assertEquals(4, merged.size(), "one participant: a 256-task target leaves whole 16x16 tiles");
        assertTrue(merged.stream().allMatch(region ->
                region.maxX - region.minX == 15 && region.maxZ - region.minZ == 15));
        grid.endTick();
    }

    /** Queues tasks, as many per chunk as the function says, and returns how many they are. */
    private static int fill(RegionGrid grid, List<Chunk> chunks, ToIntFunction<Chunk> perChunk) {
        int most = chunks.stream().mapToInt(perChunk).max().orElseThrow();
        int seq = 0;
        // Interleave chunks so enqueue order is not grouped by chunk.
        for (int round = 0; round < most; round++) {
            for (Chunk chunk : chunks) {
                if (round < perChunk.applyAsInt(chunk)) {
                    grid.enqueue(chunk.x(), chunk.z(), new Task(chunk, seq));
                    seq++;
                }
            }
        }
        return seq;
    }

    /** The chunks of a square with this corner. */
    private static List<Chunk> square(int fromX, int fromZ, int side) {
        List<Chunk> chunks = new ArrayList<>();
        for (int x = fromX; x < fromX + side; x++) {
            for (int z = fromZ; z < fromZ + side; z++) {
                chunks.add(new Chunk(x, z));
            }
        }
        return chunks;
    }

    @Test
    void everyTaskRunsOnceInEnqueueOrderAndBoxesAreDisjoint() {
        RegionGrid grid = new RegionGrid(Stage.CHUNK);
        List<Chunk> chunks = scattered(new Random(3), 300, 40);
        int queued = fill(grid, chunks, chunk -> 1 + ((chunk.x() * 31 + chunk.z() * 17) & 7));
        List<Region> regions = grid.plan(17, 2);

        Set<Integer> seen = new HashSet<>();
        for (Region region : regions) {
            int last = -1;
            for (Runnable planned : region.tasks) {
                Task task = (Task) planned;
                assertTrue(task.seq() > last, "enqueue order within a region");
                last = task.seq();
                assertTrue(seen.add(task.seq()), "task planned twice");
                Chunk chunk = task.chunk();
                assertTrue(chunk.x() >= region.minX && chunk.x() <= region.maxX
                        && chunk.z() >= region.minZ && chunk.z() <= region.maxZ, "chunk outside box");
            }
        }
        assertEquals(queued, seen.size());

        for (Region a : regions) {
            for (Region b : regions) {
                if (a == b) {
                    continue;
                }

                boolean overlap = a.minX <= b.maxX && b.minX <= a.maxX && a.minZ <= b.maxZ && b.minZ <= a.maxZ;
                assertFalse(overlap, () -> "region boxes overlap: " + a + " " + b);
            }
        }
        for (int i = 1; i < regions.size(); i++) {
            assertTrue(regions.get(i - 1).taskCount() >= regions.get(i).taskCount(), "largest first");
        }
        grid.endTick();
    }

    /** At most so many different chunks, up to so far from the origin. */
    private static List<Chunk> scattered(Random random, int count, int spread) {
        Set<Chunk> chunks = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            chunks.add(new Chunk(random.nextInt(-spread, spread), random.nextInt(-spread, spread)));
        }
        return new ArrayList<>(chunks);
    }

    @Test
    void regionsThatMayRunTogetherKeepEveryChunkBeyondIsolation() {
        int[] isolations = {1, 2, 4, 8, RegionGrid.MAX_ISOLATION};
        Random random = new Random(11);
        for (int round = 0; round < 40; round++) {
            RegionGrid grid = new RegionGrid(Stage.CHUNK);
            int isolation = isolations[round % isolations.length];
            // Dense and sparse layouts.
            int spread = round % 2 == 0 ? 12 : 60;
            fill(grid, scattered(random, 200, spread), chunk ->
                    1 + ((chunk.x() ^ chunk.z()) & 3) * (random.nextInt(10) == 0 ? 20 : 1));
            List<Region> regions = grid.plan(1 + random.nextInt(48), isolation);

            List<Set<Integer>> conflicts = conflicts(grid, regions.size());
            for (int i = 0; i < regions.size(); i++) {
                assertFalse(conflicts.get(i).contains(i), "self conflict");
                for (int j : conflicts.get(i)) {
                    assertTrue(conflicts.get(j).contains(i), "conflicts are symmetric");
                    assertTrue(grid.colours()[i] != grid.colours()[j], "conflicting regions share a colour");
                }
            }

            List<Set<Chunk>> members = regions.stream().map(RegionGridTest::chunksOf).toList();
            for (int i = 0; i < regions.size(); i++) {
                for (int j = i + 1; j < regions.size(); j++) {
                    if (!conflicts.get(i).contains(j)) {
                        assertApart(members.get(i), members.get(j), isolation, round);
                    }
                }
            }
            grid.endTick();
        }
    }

    /** The regions of the current plan that each of them conflicts with, by index. */
    private static List<Set<Integer>> conflicts(RegionGrid grid, int regions) {
        int[] start = grid.neighborStart();
        int[] neighbors = grid.neighbors();
        List<Set<Integer>> conflicts = new ArrayList<>();
        for (int i = 0; i < regions; i++) {
            Set<Integer> conflicting = new HashSet<>();
            for (int k = start[i]; k < start[i + 1]; k++) {
                conflicting.add(neighbors[k]);
            }
            conflicts.add(conflicting);
        }
        return conflicts;
    }

    private static Set<Chunk> chunksOf(Region region) {
        Set<Chunk> chunks = new HashSet<>();
        for (Runnable task : region.tasks) {
            chunks.add(((Task) task).chunk());
        }
        return chunks;
    }

    private static void assertApart(Set<Chunk> some, Set<Chunk> others, int isolation, int round) {
        for (Chunk a : some) {
            for (Chunk b : others) {
                int distance = Math.max(Math.abs(a.x() - b.x()), Math.abs(a.z() - b.z()));
                assertTrue(distance > isolation, () ->
                        "round " + round + ": " + a + " and " + b + " may run together at isolation " + isolation);
            }
        }
    }

    @Test
    void cheapWorkMergesOnceCostIsKnown() {
        RegionGrid grid = new RegionGrid(Stage.CHUNK);
        fill(grid, square(0, 0, 16), _ -> 1);
        assertEquals(256, grid.plan(100, 2).size());
        // About a nanosecond per task: far below the smallest worthwhile region.
        long[] durations = new long[256];
        Arrays.fill(durations, 1);
        grid.recordWave(256, durations);
        grid.endTick();
        fill(grid, square(0, 0, 16), _ -> 1);
        assertEquals(1, grid.plan(100, 2).size());
        grid.endTick();
    }

    @Test
    void idleChunksAreEvicted() {
        RegionGrid grid = new RegionGrid(Stage.CHUNK);
        Runnable task = () -> {
        };
        grid.beginTick();
        grid.enqueue(0, 0, task);
        grid.enqueue(-1, -1, task);
        grid.plan(4, 2);
        grid.endTick();
        assertEquals(2, grid.bucketCount());
        for (int i = 0; i < RegionGrid.IDLE_EVICT_TICKS + 2; i++) {
            grid.beginTick();
            grid.enqueue(0, 0, task);
            grid.endTick();
        }
        assertEquals(1, grid.bucketCount());
    }

    @Test
    void stablePlansAreReusedUntilTheWorkMoves() {
        RegionGrid grid = new RegionGrid(Stage.CHUNK);
        List<Chunk> chunks = square(0, 0, 8);
        fill(grid, chunks, _ -> 2);
        List<Region> first = List.copyOf(grid.plan(5, 2));
        grid.endTick();
        fill(grid, chunks, _ -> 2);
        List<Region> second = grid.plan(5, 2);
        assertEquals(first.size(), second.size(), "unchanged work reuses the plan");
        for (int i = 0; i < first.size(); i++) {
            assertSame(first.get(i), second.get(i), "unchanged work reuses the plan");
        }
        assertEquals(128, taskCount(second));
        grid.endTick();

        chunks.add(new Chunk(40, 40));
        fill(grid, chunks, _ -> 2);
        List<Region> moved = grid.plan(5, 2);
        assertTrue(moved.stream().anyMatch(region -> region.minX == 40 && region.minZ == 40),
                "a chunk outside the plan forces a replan");
        assertEquals(130, taskCount(moved));
        grid.endTick();

        for (int i = 0; i < RegionGrid.MAX_REUSES + 1; i++) {
            fill(grid, chunks, _ -> 2);
            grid.plan(5, 2);
            grid.endTick();
        }
        fill(grid, chunks, _ -> 2);
        assertEquals(130, taskCount(grid.plan(5, 2)), "a rebuilt plan still covers every task");
        grid.endTick();
    }

    private static int taskCount(List<Region> regions) {
        return regions.stream().mapToInt(Region::taskCount).sum();
    }

    @Test
    void cliqueCoverBoundsConcurrencyAcrossClusters() {
        RegionGrid grid = new RegionGrid(Stage.CHUNK);
        // Four well-separated 3x3 clusters with isolation = 2: each cluster is one clique (max 1 running at once).
        List<Chunk> clusters = square(0, 0, 3);
        clusters.addAll(square(20, 0, 3));
        clusters.addAll(square(0, 20, 3));
        clusters.addAll(square(20, 20, 3));
        fill(grid, clusters, _ -> 4);
        List<Region> regions = grid.plan(24, 2);
        assertTrue(regions.size() >= 16, "expected clusters to split into multiple regions, got " + regions.size());
        assertEquals(4, grid.maxConcurrency(),
                "four isolated 3x3 cliques at isolation 2 can run at most 4 regions at once");
        grid.endTick();

        // A single 3x3 cluster at isolation = 2 has concurrency 1.
        RegionGrid single = new RegionGrid(Stage.CHUNK);
        fill(single, square(0, 0, 3), _ -> 4);
        assertTrue(single.plan(24, 2).size() > 1);
        assertEquals(1, single.maxConcurrency());
        single.endTick();

        // Independent chunks far apart retain full concurrency.
        RegionGrid independent = new RegionGrid(Stage.CHUNK);
        List<Chunk> apart = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            apart.add(new Chunk(i * 6, 0));
        }
        fill(independent, apart, _ -> 4);
        assertEquals(12, independent.plan(24, 2).size());
        assertEquals(12, independent.maxConcurrency());
        independent.endTick();
    }

    @Test
    void measuredRegionCostsOrderCostliestChunksFirst() {
        RegionGrid grid = new RegionGrid(Stage.CHUNK);
        List<Chunk> chunks = List.of(new Chunk(0, 0), new Chunk(20, 0), new Chunk(40, 0));
        // One slow task, ten cheap ones and five in between.
        ToIntFunction<Chunk> perChunk = chunk -> switch (chunk.x()) {
            case 0 -> 1;
            case 20 -> 10;
            default -> 5;
        };

        // Unmeasured first plan orders by task count: 20 (10) -> 40 (5) -> 0 (1).
        fill(grid, chunks, perChunk);
        List<Region> first = grid.plan(8, 2);
        assertEquals(List.of(20, 40, 0), first.stream().map(region -> region.minX).toList(),
                "unmeasured plan orders by task count");
        grid.recordWave(750_000, new long[]{50_000, 200_000, 500_000});
        grid.endTick();

        // Replan (triggered by participant count change) orders by measured cost:
        // 0 (500 µs) -> 40 (200 µs) -> 20 (50 µs).
        fill(grid, chunks, perChunk);
        List<Region> replanned = grid.plan(7, 2);
        assertEquals(List.of(0, 40, 20), replanned.stream().map(region -> region.minX).toList(),
                "measured plan orders costliest region first (LPT)");
        grid.endTick();
    }
}
