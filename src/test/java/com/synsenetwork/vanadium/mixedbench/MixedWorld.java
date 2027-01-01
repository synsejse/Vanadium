package com.synsenetwork.vanadium.mixedbench;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** The bases of a run and the players who walk around them. */
final class MixedWorld {
    /** What tells that the workload kept going, summed over all bases or walkers since the setup. */
    record Health(long redstoneToggles, long corrections, long stalls) {
    }

    private final List<MixedBase> bases = new ArrayList<>();
    private final List<Walker> walkers = new ArrayList<>();

    /** Builds everything and lets the players join, who take the bases in turn. */
    MixedWorld(ServerLevel level, int baseCount, int playerCount) {
        for (int i = 0; i < baseCount; i++) {
            this.bases.add(new MixedBase(level, i));
        }
        for (int i = 0; i < playerCount; i++) {
            this.walkers.add(new Walker(level, this.bases.get(i % baseCount), i / baseCount));
        }

        // Generate and pave every route now; the first explorer pass (in warmup) generates the rest of its view.
        Set<Long> chunks = new LinkedHashSet<>();
        for (Walker walker : this.walkers) {
            chunks.addAll(walker.routeChunks());
        }
        for (long chunk : chunks) {
            level.getChunk(ChunkPos.getX(chunk), ChunkPos.getZ(chunk));
        }
        for (Walker walker : this.walkers) {
            walker.pave();
        }
        for (int i = 0; i < playerCount; i++) {
            this.walkers.get(i).join(i);
        }
    }

    /** Whether every player has loaded, in chunks that tick entities. */
    boolean isReady() {
        return this.walkers.stream().allMatch(Walker::isReady);
    }

    /** One client tick for every player. */
    void walk() {
        for (Walker walker : this.walkers) {
            walker.step();
        }
    }

    /** Looks at every base's clock; called once per tick. */
    void sample() {
        for (MixedBase base : this.bases) {
            base.sample();
        }
    }

    Health health() {
        long redstoneToggles = 0;
        for (MixedBase base : this.bases) {
            redstoneToggles += base.redstoneToggles();
        }
        long corrections = 0;
        long stalls = 0;
        for (Walker walker : this.walkers) {
            corrections += walker.corrections();
            stalls += walker.stalls();
        }
        return new Health(redstoneToggles, corrections, stalls);
    }

    /** Items that all furnaces have smelted so far. */
    int smelted() {
        int items = 0;
        for (MixedBase base : this.bases) {
            items += base.smelted();
        }
        return items;
    }

    void close() {
        for (Walker walker : this.walkers) {
            walker.leave();
        }
    }
}
