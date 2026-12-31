package com.synsenetwork.vanadium.tick;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * One stage's tasks for one wave, planned into regions that adapt to where the work is.
 *
 * <p>Tasks are recorded per chunk in enqueue order. Chunks live in dense {@link #TILE}×{@link #TILE} tiles. Before the
 * wave, each active tile is split like a quadtree: a square splits into quadrants while it holds more than the target
 * number of tasks, so crowded areas become single-chunk regions and quiet ones stay merged, sparing cheap stages
 * per-region overhead. Square weights come from per-tile prefix sums, so planning a tile is linear in its size. Each
 * region is the bounding box of its chunks, and its tasks keep enqueue order.
 *
 * <p>Safety: two regions conflict, and never run at the same time, when their boxes are within the isolation distance
 * of each other (Chebyshev, in chunks). Every chunk lies in its region's box, so any two chunks within the isolation
 * distance belong to conflicting regions. Boxes are disjoint, so each region stamps its box into its tile, and scanning
 * the ring around a box finds exactly the conflicting boxes; the relation is symmetric, as {@link ClaimWave} and
 * {@link DataflowWave} require. Work of different {@link World}s never conflicts.
 *
 * <p>Server-thread only outside a wave; workers only run the planned regions.
 */
public final class RegionGrid {
    /** Side of a tile and of the largest region, in chunks. */
    static final int TILE = 16;
    private static final int TILE_SHIFT = 4;
    private static final int TILE_MASK = TILE - 1;

    /** Largest supported isolation: a conflict ring then never reaches past adjacent tiles. */
    public static final int MAX_ISOLATION = TILE;

    /** Regions per participant the split aims for when work is heavy enough to pay for them. */
    static final int SPLIT_FACTOR = 4;

    /** Smallest region worth claiming, as estimated work. */
    private static final double MIN_REGION_NANOS = 25_000;
    private static final double COST_SMOOTHING = 0.2;

    /** Waves a plan may be reused before it is rebuilt from the current load. */
    static final int MAX_REUSES = 20;
    static final int IDLE_EVICT_TICKS = 100;
    private static final int INITIAL_CAPACITY = 256;

    private static final Comparator<Region> HEAVIEST_FIRST = (a, b) -> Integer.compare(b.weight, a.weight);

    private static final Comparator<Region> COSTLIEST_FIRST = (a, b) -> a.costNanos != b.costNanos
            ? Long.compare(b.costNanos, a.costNanos) : Integer.compare(b.weight, a.weight);

    /** One level's tiles, by packed tile position. */
    static final class World {
        final String name;
        private final Long2ObjectOpenHashMap<Tile> tiles = new Long2ObjectOpenHashMap<>();

        private World(String name) {
            this.name = name;
        }
    }

    /** {@link #TILE}×{@link #TILE} chunks of a level. */
    static final class Tile {
        final World world;
        private final int tileX;
        private final int tileZ;

        /** By (x * {@link #TILE} + z) within the tile; null for a chunk without tasks lately. */
        private final @Nullable Bucket[] buckets = new Bucket[TILE * TILE];

        /** 2D prefix sums of task counts over (TILE + 1)² entries; row and column 0 stay zero. */
        private final int[] sums = new int[(TILE + 1) * (TILE + 1)];

        /** Region index + 1 owning each chunk through its box this wave, 0 for none. */
        private final int[] owners = new int[TILE * TILE];

        /** Neighbouring tiles by (dx + 1) + 3 * (dz + 1), refreshed when building conflicts; null when absent. */
        private final @Nullable Tile[] around = new Tile[9];
        private long activeWave = -1;
        private long lastActiveTick;

        /**
         * Lower bound on every live bucket's {@link Bucket#lastActiveTick} in this tile; avoids scanning active tiles
         * every tick.
         */
        private long earliestBucketTick = Long.MAX_VALUE;
        private int bucketCount;

        private Tile(World world, int tileX, int tileZ) {
            this.world = world;
            this.tileX = tileX;
            this.tileZ = tileZ;
        }
    }

    /** One chunk's part in the waves. */
    private static final class Bucket {
        /** Tasks of the coming wave. */
        private int count;
        private long lastActiveTick;

        /** Smoothed measured execution time (ns) of this chunk's tasks in recent waves; 0 until measured. */
        private long costNanos;

        /** The region of plan {@link #planGeneration}; meaningless for any other plan. */
        private @Nullable Region region;
        private int planGeneration;
    }

    private final Stage stage;
    private final Map<String, World> worlds = new HashMap<>();
    private World world = new World("");
    private long lastTileKey;

    /** The tile of the last {@link #enqueue}d task, at {@link #lastTileKey}, or null. */
    private @Nullable Tile lastTile;
    private final List<Tile> activeTiles = new ArrayList<>();
    private final List<Bucket> activeBuckets = new ArrayList<>();

    /** The queued tasks in order, and the chunk of each. */
    private @Nullable Runnable[] logTasks = new Runnable[INITIAL_CAPACITY];
    private @Nullable Bucket[] logOwners = new Bucket[INITIAL_CAPACITY];
    private int logSize;
    private long tick;
    private long wave;

    private final List<Region> pool = new ArrayList<>();
    private final List<Region> planned = new ArrayList<>();

    /** What the current plan was made for; it is reused while it still covers every active chunk ({@link #plan}). */
    private int planGeneration;
    private int planParticipants;
    private int planIsolation;
    private int planTasks;

    /** Tasks a region of the plan may hold before it splits. */
    private int planTarget;
    private int reuses;

    /** Conflicts of region i are {@link #neighbors} from neighborStart[i] until neighborStart[i + 1]. */
    private int[] neighborStart = new int[64];
    private int[] neighbors = new int[256];

    /** Greedy colouring of the conflict graph in largest-first order; conflicting regions differ. */
    private int[] colours = new int[64];

    /** Persists with its arrays and participants across waves. */
    private final DataflowWave dataflow = new DataflowWave();

    // Scratch of the planning, marked with the region being looked at instead of being cleared.
    private int[] stamps = new int[64];
    private int[] colourStamps = new int[64];
    private int[] cliqueOf = new int[64];
    private int[] cliqueSize = new int[64];
    private int[] cliqueHits = new int[64];
    private int[] cliqueStamp = new int[64];

    /** Upper bound on simultaneously runnable regions in the current plan, from a greedy clique cover. */
    private int maxConcurrency;

    /** Estimated cost of one task, from previous waves; sets the smallest region worth claiming. */
    private double nanosPerTask;

    /** Per-region durations, filled by waves and consumed by {@link #recordWave}. */
    private long[] regionDurations = new long[64];

    public RegionGrid(Stage stage) {
        this.stage = stage;
        this.worlds.put(this.world.name, this.world);
    }

    public Stage stage() {
        return this.stage;
    }

    public boolean isEmpty() {
        return this.logSize == 0;
    }

    public int taskCount() {
        return this.logSize;
    }

    /** Estimated work of the queued tasks, or 0 before any wave was measured. */
    double estimatedNanos() {
        return this.nanosPerTask * this.logSize;
    }

    /** Estimated work per region of the current plan, or 0 before any wave was measured. */
    double nanosPerRegion() {
        return this.planned.isEmpty() ? 0 : this.nanosPerTask * this.logSize / this.planned.size();
    }

    int[] neighborStart() {
        return this.neighborStart;
    }

    int[] neighbors() {
        return this.neighbors;
    }

    /** For tests. */
    int[] colours() {
        return this.colours;
    }

    /** The current plan's, for a wave that follows its colours. */
    DataflowWave dataflow() {
        return this.dataflow;
    }

    int maxConcurrency() {
        return this.maxConcurrency;
    }

    /** For tests: chunks with tasks lately. */
    int bucketCount() {
        int count = 0;
        for (World world : this.worlds.values()) {
            for (Tile tile : world.tiles.values()) {
                count += tile.bucketCount;
            }
        }
        return count;
    }

    /** Returns a reusable duration buffer with at least {@code count} slots. */
    long[] durationBuffer(int count) {
        if (this.regionDurations.length < count) {
            this.regionDurations = new long[Math.max(count, this.regionDurations.length * 2)];
        }
        return this.regionDurations;
    }

    /** The level whose chunks the following {@link #enqueue}s mean. */
    public void selectWorld(String name) {
        World selected = this.worlds.get(name);
        if (selected == null) {
            selected = new World(name);
            this.worlds.put(name, selected);
        }
        this.world = selected;
        this.lastTile = null;
    }

    public void enqueue(int chunkX, int chunkZ, Runnable task) {
        Tile tile = this.tileAt(chunkX >> TILE_SHIFT, chunkZ >> TILE_SHIFT);
        int slot = (chunkX & TILE_MASK) * TILE + (chunkZ & TILE_MASK);
        Bucket bucket = tile.buckets[slot];
        if (bucket == null) {
            bucket = new Bucket();
            tile.buckets[slot] = bucket;
            tile.bucketCount++;
            tile.earliestBucketTick = Math.min(tile.earliestBucketTick, this.tick);
        }
        if (bucket.count++ == 0) {
            this.activeBuckets.add(bucket);
            bucket.lastActiveTick = this.tick;
            tile.lastActiveTick = this.tick;
            if (tile.activeWave != this.wave) {
                tile.activeWave = this.wave;
                this.activeTiles.add(tile);
            }
        }

        if (this.logSize == this.logTasks.length) {
            this.logTasks = Arrays.copyOf(this.logTasks, this.logSize * 2);
            this.logOwners = Arrays.copyOf(this.logOwners, this.logSize * 2);
        }
        this.logTasks[this.logSize] = task;
        this.logOwners[this.logSize] = bucket;
        this.logSize++;
    }

    private Tile tileAt(int tileX, int tileZ) {
        long key = pack(tileX, tileZ);
        Tile tile = this.lastTile;
        if (tile != null && this.lastTileKey == key) {
            return tile;
        }

        // Plain get/put: a capturing computeIfAbsent lambda would allocate on every enqueue.
        tile = this.world.tiles.get(key);
        if (tile == null) {
            tile = new Tile(this.world, tileX, tileZ);
            this.world.tiles.put(key, tile);
        }
        this.lastTileKey = key;
        this.lastTile = tile;
        return tile;
    }

    private static long pack(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    /**
     * Plans this wave's regions, largest first, with conflict lists for {@code isolation} and a colouring that orders
     * conflicting regions. The returned list and the arrays stay valid until the next plan.
     *
     * <p>Planning a crowded stage costs hundreds of microseconds on the server thread, mostly cache misses, so the
     * previous plan is kept while every active chunk still belongs to one of its regions, for up to {@link #MAX_REUSES}
     * waves, while the task count stays within a quarter of the planned one and while the region size target (which
     * follows measured task cost) stays within a factor of two. Conflicts are defined on region boxes, so a reused plan
     * is exactly as safe as a fresh one; regions whose chunks went quiet simply run empty.
     */
    List<Region> plan(int participants, int isolation) {
        if (this.logSize == 0) {
            return List.of();
        }

        int clamped = Math.clamp(isolation, 1, MAX_ISOLATION);
        int target = this.targetTasks(participants);
        if (this.canReuse(participants, clamped, target)) {
            this.reuses++;
        } else {
            this.replan(participants, clamped, target);
        }
        for (int i = 0; i < this.logSize; i++) {
            this.logOwners[i].region.tasks.add(this.logTasks[i]);
        }
        return this.planned;
    }

    /**
     * Tasks a region may hold before it splits: a share of the work per participant, at least the smallest worthwhile
     * region.
     */
    private int targetTasks(int participants) {
        int share = Math.max(1, this.logSize / (participants * SPLIT_FACTOR));
        return this.nanosPerTask > 0
                ? Math.max(share, (int) Math.ceil(MIN_REGION_NANOS / this.nanosPerTask)) : share;
    }

    private boolean canReuse(int participants, int isolation, int target) {
        if (this.planned.isEmpty() || this.reuses >= MAX_REUSES || participants != this.planParticipants
                || isolation != this.planIsolation) {
            return false;
        }
        if (Math.abs(this.logSize - this.planTasks) * 4 > this.planTasks) {
            return false;
        }
        if (target > this.planTarget * 2 || target * 2 < this.planTarget) {
            return false;
        }

        for (Bucket bucket : this.activeBuckets) {
            if (bucket.planGeneration != this.planGeneration) {
                return false;
            }
        }
        return true;
    }

    private void replan(int participants, int isolation, int target) {
        this.planned.clear();
        this.planGeneration++;
        this.reuses = 0;
        this.planParticipants = participants;
        this.planIsolation = isolation;
        this.planTasks = this.logSize;
        this.planTarget = target;

        for (Tile tile : this.activeTiles) {
            sumTasks(tile);
            this.split(tile, 0, 0, TILE);
        }
        this.sortByCost();
        this.findConflicts(isolation);
        this.colour();
        this.dataflow.plan(this.planned.size(), this.neighborStart, this.neighbors, this.colours);
        this.boundConcurrency();
    }

    /** Fills the tile's prefix sums. */
    private static void sumTasks(Tile tile) {
        int[] sums = tile.sums;
        int row = TILE + 1;
        for (int x = 0; x < TILE; x++) {
            int line = 0;
            for (int z = 0; z < TILE; z++) {
                Bucket bucket = tile.buckets[x * TILE + z];
                if (bucket != null) {
                    line += bucket.count;
                }
                sums[(x + 1) * row + z + 1] = sums[x * row + z + 1] + line;
            }
        }
    }

    /** Tasks in the tile-local square [x0, x0 + size) × [z0, z0 + size). */
    private static int weight(Tile tile, int x0, int z0, int size) {
        int[] sums = tile.sums;
        int row = TILE + 1;
        return sums[(x0 + size) * row + z0 + size] - sums[x0 * row + z0 + size]
                - sums[(x0 + size) * row + z0] + sums[x0 * row + z0];
    }

    private void split(Tile tile, int x0, int z0, int size) {
        int tasks = weight(tile, x0, z0, size);
        if (tasks == 0) {
            return;
        }
        if (tasks <= this.planTarget || size == 1) {
            this.makeRegion(tile, x0, z0, size);
            return;
        }

        int half = size / 2;
        this.split(tile, x0, z0, half);
        this.split(tile, x0 + half, z0, half);
        this.split(tile, x0, z0 + half, half);
        this.split(tile, x0 + half, z0 + half, half);
    }

    private void makeRegion(Tile tile, int x0, int z0, int size) {
        if (this.planned.size() == this.pool.size()) {
            this.pool.add(new Region());
        }
        Region region = this.pool.get(this.planned.size());

        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (int x = x0; x < x0 + size; x++) {
            for (int z = z0; z < z0 + size; z++) {
                Bucket bucket = tile.buckets[x * TILE + z];
                if (bucket == null || bucket.count == 0) {
                    continue;
                }

                bucket.region = region;
                bucket.planGeneration = this.planGeneration;
                minX = Math.min(minX, x);
                minZ = Math.min(minZ, z);
                maxX = Math.max(maxX, x);
                maxZ = Math.max(maxZ, z);
            }
        }

        int baseX = tile.tileX << TILE_SHIFT;
        int baseZ = tile.tileZ << TILE_SHIFT;
        region.tile = tile;
        region.minX = baseX + minX;
        region.minZ = baseZ + minZ;
        region.maxX = baseX + maxX;
        region.maxZ = baseZ + maxZ;
        this.planned.add(region);
    }

    /**
     * Orders regions longest-processing-time first: measured per-chunk costs when history exists, otherwise task count.
     * Starting the slowest regions at index 0 / colour 0 minimizes wave tail wait.
     */
    private void sortByCost() {
        for (Region region : this.planned) {
            region.weight = 0;
            region.costNanos = 0;
        }

        boolean hasCost = false;
        long fallbackPerTask = (long) this.nanosPerTask;
        for (Bucket bucket : this.activeBuckets) {
            Region region = bucket.region;
            region.weight += bucket.count;
            if (bucket.costNanos > 0) {
                hasCost = true;
                region.costNanos += bucket.costNanos;
            } else {
                region.costNanos += bucket.count * fallbackPerTask;
            }
        }
        this.planned.sort(hasCost ? COSTLIEST_FIRST : HEAVIEST_FIRST);
    }

    /**
     * Region i conflicts with every region whose box lies within {@code isolation} of its own: each box is stamped into
     * its tile, and the ring around box i is read through the tile and its eight neighbours.
     */
    private void findConflicts(int isolation) {
        int count = this.planned.size();
        if (this.neighborStart.length < count + 1) {
            this.neighborStart = new int[(count + 1) * 2];
        }
        if (this.stamps.length < count) {
            this.stamps = new int[count * 2];
        }
        Arrays.fill(this.stamps, 0, count, -1);
        for (int i = 0; i < count; i++) {
            stampBox(this.planned.get(i), i + 1);
        }
        for (Tile tile : this.activeTiles) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    tile.around[(dx + 1) + 3 * (dz + 1)] = tile.world.tiles.get(pack(tile.tileX + dx, tile.tileZ + dz));
                }
            }
        }

        int conflicts = 0;
        for (int i = 0; i < count; i++) {
            this.neighborStart[i] = conflicts;
            conflicts = this.scanRing(i, isolation, conflicts);
        }
        this.neighborStart[count] = conflicts;
        for (int i = 0; i < count; i++) {
            stampBox(this.planned.get(i), 0);
        }
    }

    /** Adds the regions around region {@code i} to {@link #neighbors} from {@code end} on; returns the new end. */
    private int scanRing(int i, int isolation, int end) {
        Region region = this.planned.get(i);
        Tile tile = region.tile;
        // Tile-local box; the ring reaches at most MAX_ISOLATION into neighbouring tiles.
        int boxMinX = region.minX & TILE_MASK;
        int boxMinZ = region.minZ & TILE_MASK;
        int boxMaxX = region.maxX & TILE_MASK;
        int boxMaxZ = region.maxZ & TILE_MASK;
        for (int x = boxMinX - isolation; x <= boxMaxX + isolation; x++) {
            boolean insideX = x >= boxMinX && x <= boxMaxX;
            int z = boxMinZ - isolation;
            while (z <= boxMaxZ + isolation) {
                if (insideX && z == boxMinZ) {
                    // Inside the box: only this region.
                    z = boxMaxZ + 1;
                    continue;
                }

                Tile other = tile.around[(x >> TILE_SHIFT) + 1 + 3 * ((z >> TILE_SHIFT) + 1)];
                if (other != null && other.activeWave == this.wave) {
                    int owner = other.owners[(x & TILE_MASK) * TILE + (z & TILE_MASK)] - 1;
                    if (owner >= 0 && this.stamps[owner] != i) {
                        this.stamps[owner] = i;
                        if (end == this.neighbors.length) {
                            this.neighbors = Arrays.copyOf(this.neighbors, end * 2);
                        }
                        this.neighbors[end++] = owner;
                    }
                }
                z++;
            }
        }
        return end;
    }

    /** Writes {@code value} over the region's box in its tile's owner array. */
    private static void stampBox(Region region, int value) {
        int[] owners = region.tile.owners;
        for (int x = region.minX & TILE_MASK; x <= (region.maxX & TILE_MASK); x++) {
            for (int z = region.minZ & TILE_MASK; z <= (region.maxZ & TILE_MASK); z++) {
                owners[x * TILE + z] = value;
            }
        }
    }

    /** Smallest colour unused by already-coloured conflicts, visiting regions largest first. */
    private void colour() {
        int count = this.planned.size();
        if (this.colours.length < count) {
            this.colours = new int[count * 2];
        }
        Arrays.fill(this.colours, 0, count, -1);
        for (int i = 0; i < count; i++) {
            int degree = this.neighborStart[i + 1] - this.neighborStart[i];
            if (this.colourStamps.length < degree + 1) {
                this.colourStamps = new int[(degree + 1) * 2];
            }
            for (int k = this.neighborStart[i]; k < this.neighborStart[i + 1]; k++) {
                int taken = this.colours[this.neighbors[k]];
                if (taken >= 0 && taken <= degree) {
                    this.colourStamps[taken] = i + 1;
                }
            }

            int colour = 0;
            while (this.colourStamps[colour] == i + 1) {
                colour++;
            }
            this.colours[i] = colour;
        }
        Arrays.fill(this.colourStamps, 0);
    }

    /**
     * Greedy clique cover of the conflict graph: every clique is a set of mutually conflicting regions, so at most one
     * region per clique can run at a time. The number of cliques is therefore a sound upper bound on maximum
     * concurrency, keeping conflict-bound waves from waking workers that would only spin.
     */
    private void boundConcurrency() {
        int count = this.planned.size();
        if (count <= 1) {
            this.maxConcurrency = count;
            return;
        }

        if (this.cliqueOf.length < count) {
            int size = count * 2;
            this.cliqueOf = new int[size];
            this.cliqueSize = new int[size];
            this.cliqueHits = new int[size];
            this.cliqueStamp = new int[size];
        }
        Arrays.fill(this.cliqueOf, 0, count, -1);
        int cliques = 0;
        for (int i = 0; i < count; i++) {
            int clique = this.cliqueFor(i);
            if (clique < 0) {
                clique = cliques++;
                this.cliqueSize[clique] = 0;
            }
            this.cliqueOf[i] = clique;
            this.cliqueSize[clique]++;
        }
        Arrays.fill(this.cliqueStamp, 0, cliques, 0);
        this.maxConcurrency = cliques;
    }

    /** A clique whose every region conflicts with region {@code i}, or -1. */
    private int cliqueFor(int i) {
        int mark = i + 1;
        for (int k = this.neighborStart[i]; k < this.neighborStart[i + 1]; k++) {
            int clique = this.cliqueOf[this.neighbors[k]];
            if (clique < 0) {
                continue;
            }

            if (this.cliqueStamp[clique] != mark) {
                this.cliqueStamp[clique] = mark;
                this.cliqueHits[clique] = 0;
            }
            if (++this.cliqueHits[clique] == this.cliqueSize[clique]) {
                return clique;
            }
        }
        return -1;
    }

    /**
     * Feeds back this wave's busy time (for region sizing) and per-region durations (for longest-first ordering on the
     * next plan). Must be called before {@link #endTick} clears the wave.
     */
    void recordWave(long busyNanos, long[] regionNanos) {
        if (this.logSize == 0) {
            return;
        }

        double sample = (double) busyNanos / this.logSize;
        this.nanosPerTask = this.nanosPerTask == 0
                ? sample : this.nanosPerTask + (sample - this.nanosPerTask) * COST_SMOOTHING;
        for (int i = 0; i < this.planned.size(); i++) {
            this.planned.get(i).measuredNanos = regionNanos[i];
        }
        for (Bucket bucket : this.activeBuckets) {
            Region region = bucket.region;
            if (region == null || region.tasks.isEmpty()) {
                continue;
            }

            long share = Math.max(1, region.measuredNanos * bucket.count / region.tasks.size());
            bucket.costNanos = bucket.costNanos == 0
                    ? share : bucket.costNanos + ((share - bucket.costNanos) >> 2);
        }
    }

    /** Starts a new tick: evicts chunks and tiles idle for {@link #IDLE_EVICT_TICKS} stage begins. */
    void beginTick() {
        this.tick++;
        this.endTick();
        for (World world : this.worlds.values()) {
            this.evictIdle(world.tiles);
        }
    }

    private void evictIdle(Long2ObjectOpenHashMap<Tile> tiles) {
        Iterator<Tile> iterator = tiles.values().iterator();
        while (iterator.hasNext()) {
            Tile tile = iterator.next();
            if (this.tick - tile.lastActiveTick > IDLE_EVICT_TICKS) {
                if (this.lastTile == tile) {
                    this.lastTile = null;
                }
                iterator.remove();
                continue;
            }
            if (this.tick - tile.earliestBucketTick <= IDLE_EVICT_TICKS) {
                continue;
            }

            long earliest = Long.MAX_VALUE;
            for (int slot = 0; slot < tile.buckets.length; slot++) {
                Bucket bucket = tile.buckets[slot];
                if (bucket == null) {
                    continue;
                }
                if (this.tick - bucket.lastActiveTick > IDLE_EVICT_TICKS) {
                    tile.buckets[slot] = null;
                    tile.bucketCount--;
                } else {
                    earliest = Math.min(earliest, bucket.lastActiveTick);
                }
            }
            tile.earliestBucketTick = earliest;
        }
    }

    /** Clears this wave's tasks; keeps the plan, tiles, buckets and scratch for reuse. */
    void endTick() {
        for (Bucket bucket : this.activeBuckets) {
            bucket.count = 0;
        }
        this.activeBuckets.clear();
        for (Region region : this.planned) {
            region.tasks.clear();
        }
        this.activeTiles.clear();
        this.wave++;
        Arrays.fill(this.logTasks, 0, this.logSize, null);
        Arrays.fill(this.logOwners, 0, this.logSize, null);
        this.logSize = 0;
    }
}
