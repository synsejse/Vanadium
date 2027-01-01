package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Looks for places for monsters in one area of 8 by 8 chunks: an owner of its own, with a few starts in each turn. It
 * has at most one request at a time, and its answer goes into a queue. It changes nothing in the world, so it also
 * finishes what {@code /tick freeze} has overtaken, and the host looks at the answer once the game goes on.
 */
final class AreaScout implements Turn {
    /** In one turn. Chosen, not measured. */
    private static final int MAX_STARTS = 16;

    /**
     * After so many starts that came to missing terrain it gives up the rest. Mobs that can't move without their
     * terrain wait in the same queue for it. Chosen, not measured.
     */
    static final int MAX_MISSING = 8;

    private final int areaX;
    private final int areaZ;
    private final PackFinder finder;
    private final Queue<AreaScout> answered;

    /** Set by the host, and taken by the turn that begins with it. */
    private final AtomicReference<SpawnStart @Nullable []> requested = new AtomicReference<>();

    /** The turns', until this is in {@link #answered}. From then on the host's, until its next request. */
    private SpawnStart @Nullable [] current;
    private int nextStart;
    private int missing;
    private List<SpawnCluster> clusters = List.of();

    /** @param answered gets this after each request; safe for any thread */
    AreaScout(int areaX, int areaZ, PackFinder finder, Queue<AreaScout> answered) {
        this.areaX = areaX;
        this.areaZ = areaZ;
        this.finder = finder;
        this.answered = answered;
    }

    int areaX() {
        return this.areaX;
    }

    int areaZ() {
        return this.areaZ;
    }

    /** Host, once the request before is answered. The caller signals the owner, and doesn't change the array. */
    void request(SpawnStart[] starts) {
        if (!this.requested.compareAndSet(null, starts)) {
            throw new IllegalStateException("the request before this one has not begun");
        }
    }

    /** For whoever took this from the queue of answers, as {@link #isCutShort}. */
    List<SpawnCluster> clusters() {
        return this.clusters;
    }

    /** Whether so much terrain was missing that some starts were left out. */
    boolean isCutShort() {
        return this.missing >= MAX_MISSING;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        SpawnStart[] starts = this.current;
        if (starts == null) {
            starts = this.requested.getAndSet(null);
            if (starts == null) {
                return;
            }
            this.current = starts;
            this.nextStart = 0;
            this.missing = 0;
            this.clusters = new ArrayList<>();
        }

        int end = Math.min(starts.length, this.nextStart + MAX_STARTS);
        for (; this.nextStart < end && !this.isCutShort(); this.nextStart++) {
            List<SpawnSite[]> packs = new ArrayList<>();
            if (!this.finder.find(starts[this.nextStart], worker, packs)) {
                this.missing++;
            }
            if (!packs.isEmpty()) {
                this.clusters.add(new SpawnCluster(this.nextStart, packs.toArray(new SpawnSite[0][])));
            }
        }
        if (this.nextStart < starts.length && !this.isCutShort()) {
            handle.signal();
            return;
        }

        this.finder.gate().scouted(this.areaX, this.areaZ, this.clusters.size());
        this.current = null;
        this.answered.add(this);
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        int firstX = this.areaX << SpawnAreas.CHUNK_SHIFT;
        int firstZ = this.areaZ << SpawnAreas.CHUNK_SHIFT;
        return "the search for places for monsters in the 8 by 8 chunks from " + firstX + " " + firstZ;
    }
}
