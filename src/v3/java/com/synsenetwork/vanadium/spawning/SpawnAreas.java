package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.world.level.ChunkPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The areas of one level in which monsters may spawn, each of 8 by 8 chunks with an {@link AreaScout} of its own. No
 * area waits for another: one whose scout takes long only misses its own attempts, which nobody makes up for.
 *
 * <p>A scout gets permits with its starts, one for each monster that may come of them. Together the areas never have
 * more than the level has room for, so their answers can arrive in any order and number. What an area doesn't use
 * comes back with its answer, or once it is forgotten because nobody has offered it a start for a while.
 *
 * <p>Host. Knows the chunks only as objects, so that tests need no level.
 *
 * @param <C> the chunk of a start, by identity
 */
final class SpawnAreas<C> implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** From a chunk's position to that of its area. */
    static final int CHUNK_SHIFT = 3;

    /** In a request: one for each chunk. */
    static final int MAX_STARTS = 1 << 2 * CHUNK_SHIFT;

    /** That an area can have at a time. Chosen, not measured. */
    static final int MAX_PERMITS = 8;

    /** An area without a start for so long is forgotten, in ticks. Chosen, not measured. */
    static final int MAX_IDLE_TICKS = 40;

    /** How long an area waits for missing terrain before it asks for more, in ticks. Chosen, not measured. */
    static final int RETRY_TICKS = 10;

    /** One that has a scout. */
    static final class Area<C> {
        private final AreaScout scout;
        private final TurnHandle handle;

        /** What was offered since the last request or belongs to it, and the chunk of each. */
        private final List<SpawnStart> starts = new ArrayList<>();
        private final List<C> chunks = new ArrayList<>();

        /** From the request until {@link SpawnAreas#finish}. */
        private boolean isOut;
        private int permits;

        /** Of the answer. */
        private int nextCluster;

        /** The last one in which a start was offered. */
        private long lastTick;

        /** The first one in which it takes starts again. */
        private long retryTick;

        private Area(AreaScout scout, TurnHandle handle) {
            this.scout = scout;
            this.handle = handle;
        }

        /** The next of the answer, or null if there is none left. */
        @Nullable SpawnCluster nextCluster() {
            List<SpawnCluster> clusters = this.scout.clusters();
            return this.nextCluster < clusters.size() ? clusters.get(this.nextCluster++) : null;
        }

        /** The chunk that the start was offered with. */
        C chunkOf(SpawnCluster cluster) {
            return this.chunks.get(cluster.start());
        }

        boolean hasPermit() {
            return this.permits > 0;
        }

        private void clearStarts() {
            this.starts.clear();
            this.chunks.clear();
        }
    }

    private final PackFinder finder;
    private final TurnPool pool;

    /** By packed position. */
    private final Long2ObjectOpenHashMap<Area<C>> areas = new Long2ObjectOpenHashMap<>();

    /** Those with starts for the next request, in the order of their first one. */
    private final List<Area<C>> offered = new ArrayList<>();

    /** Filled by the workers. Also has scouts of areas that are forgotten. */
    private final Queue<AreaScout> answers = new ConcurrentLinkedQueue<>();

    /** Whose answer the host looks at. */
    private @Nullable Area<C> answered;

    /** Of all areas together. */
    private int permits;

    private long tick;
    private boolean warnedOfFullPool;

    SpawnAreas(PackFinder finder, TurnPool pool) {
        this.finder = finder;
        this.pool = pool;
    }

    int size() {
        return this.areas.size();
    }

    /** How many monsters the areas may still add. */
    int permits() {
        return this.permits;
    }

    /** Keeps the start for the next request of its area. It is dropped while the area has one on its way. */
    void offer(C chunk, int chunkX, int chunkZ, SpawnStart start) {
        long position = ChunkPos.pack(chunkX >> CHUNK_SHIFT, chunkZ >> CHUNK_SHIFT);
        Area<C> area = this.areas.get(position);
        if (area == null) {
            area = this.admit(chunkX >> CHUNK_SHIFT, chunkZ >> CHUNK_SHIFT);
            if (area == null) {
                return;
            }
            this.areas.put(position, area);
        }

        area.lastTick = this.tick;
        if (area.isOut || this.tick < area.retryTick || area.starts.size() == MAX_STARTS) {
            return;
        }
        if (area.starts.isEmpty()) {
            this.offered.add(area);
        }
        area.starts.add(start);
        area.chunks.add(chunk);
    }

    private @Nullable Area<C> admit(int areaX, int areaZ) {
        AreaScout scout = new AreaScout(areaX, areaZ, this.finder, this.answers);
        int home = Math.floorMod(HashCommon.mix(ChunkPos.pack(areaX, areaZ)), this.pool.workerCount());
        // Not BACKGROUND: generation may take all of those workers for longer.
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, scout);
        if (handle == null) {
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("Vanadium's workers are full. In some places no monsters spawn until there is room");
            }
            return null;
        }
        return new Area<>(scout, handle);
    }

    /**
     * After the starts of a tick: sends them to their scouts with a share of the room that is left, and forgets areas
     * that had none for long. Where there is no share the starts are dropped.
     *
     * @param room how many more monsters the level can have, without regard to the permits that are out
     */
    void endTick(int room) {
        int left = Math.max(0, room - this.permits);
        for (int i = 0; i < this.offered.size(); i++) {
            Area<C> area = this.offered.get(i);
            int share = Math.min(left, Math.clamp(left / (this.offered.size() - i), 1, MAX_PERMITS));
            if (share == 0) {
                area.clearStarts();
                continue;
            }

            left -= share;
            this.permits += share;
            area.permits = share;
            area.isOut = true;
            area.nextCluster = 0;
            area.scout.request(area.starts.toArray(new SpawnStart[0]));
            area.handle.signal();
        }
        this.offered.clear();

        ObjectIterator<Area<C>> present = this.areas.values().iterator();
        while (present.hasNext()) {
            Area<C> area = present.next();
            if (this.tick - area.lastTick >= MAX_IDLE_TICKS) {
                this.forget(area);
                present.remove();
            }
        }
        this.tick++;
    }

    /** The area whose answer is next, and the same one until {@link #finish}. Null if there is none at the moment. */
    @Nullable Area<C> nextAnswer() {
        while (this.answered == null) {
            AreaScout scout = this.answers.poll();
            if (scout == null) {
                return null;
            }
            // Another one if the area was forgotten and came back.
            Area<C> area = this.areas.get(ChunkPos.pack(scout.areaX(), scout.areaZ()));
            if (area != null && area.scout == scout) {
                this.answered = area;
            }
        }
        return this.answered;
    }

    /** Before a monster is added, which counts for the level from then on. */
    void usePermit(Area<C> area) {
        if (!area.hasPermit()) {
            throw new IllegalStateException("an area without a permit may not add a monster");
        }
        area.permits--;
        this.permits--;
    }

    /** Takes back what is left of the area's permits. It can have starts again. */
    void finish(Area<C> area) {
        this.returnPermits(area);
        this.answered = null;
        area.isOut = false;
        area.clearStarts();
        if (area.scout.isCutShort()) {
            area.retryTick = this.tick + RETRY_TICKS;
        }
    }

    private void returnPermits(Area<C> area) {
        this.permits -= area.permits;
        area.permits = 0;
    }

    /** A turn that runs goes on, but nobody looks at its answer. */
    private void forget(Area<C> area) {
        area.handle.retire();
        this.returnPermits(area);
        if (this.answered == area) {
            this.answered = null;
        }
    }

    /** Forgets all of them without waiting for a turn. Calling it again does nothing. */
    @Override
    public void close() {
        this.areas.values().forEach(this::forget);
        this.areas.clear();
        this.offered.clear();
        this.answers.clear();
    }
}
