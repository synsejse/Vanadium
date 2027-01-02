package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import com.synsenetwork.vanadium.locate.StructureChunks.Sighting;
import com.synsenetwork.vanadium.locate.StructureWalk.Candidate;
import com.synsenetwork.vanadium.travel.ChunkLoad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Vanilla's {@code ChunkGenerator.findNearestMapStructure} without its waits for the disk and for chunks. Batches of
 * places are looked at in the background, a few ahead, and count in vanilla's order. Only a place at which a structure
 * could be needs its chunk, and at most one of them is loaded at a time. So no chunk is generated that vanilla's search
 * wouldn't generate, too. Server thread.
 */
final class StructureScan implements LocateSearch {
    /** How many places are looked at together. Chosen, not measured. */
    static final int BATCH_SIZE = 32;

    /** How many batches are looked at ahead. Chosen, not measured. */
    static final int MAX_BATCHES = 16;

    private record Batch(List<Candidate> candidates, CompletableFuture<Sighting[]> sightings) {
    }

    private final StructureChunks chunks;
    private final BlockPos origin;
    private final List<StructureWalk.Group> groups;
    private final long seed;

    /** Null until the level knows its places in rings. */
    private @Nullable StructureWalk walk;

    /** Oldest first. */
    private final ArrayDeque<Batch> batches = new ArrayDeque<>();

    /** In the oldest batch. */
    private int nextCandidate;

    /** As most searches end close to the origin, they look no farther ahead than they have come already. */
    private int finishedBatches;

    /** Of the chunk of the next candidate, if that is needed. */
    private @Nullable ChunkLoad load;

    /** The last one with a structure. */
    private @Nullable Candidate hit;

    /** The nearest so far, and the square of its distance in blocks. */
    private @Nullable Pair<BlockPos, Holder<Structure>> found;
    private double foundDistance = Double.MAX_VALUE;

    /** @param seed of the level's structures */
    StructureScan(StructureChunks chunks, BlockPos origin, List<StructureWalk.Group> groups, long seed) {
        this.chunks = chunks;
        this.origin = origin;
        this.groups = groups;
        this.seed = seed;
    }

    @Override
    public boolean advance() {
        if (this.walk == null) {
            if (!this.chunks.areRingsKnown()) {
                return false;
            }
            this.walk = new StructureWalk(this.origin, this.groups, this.seed, this.chunks::ringPositions);
        }

        this.lookAhead(this.walk);
        while (true) {
            Batch batch = this.batches.peek();
            if (batch == null) {
                this.lookAhead(this.walk);
                return this.batches.isEmpty();
            }
            if (this.nextCandidate == batch.candidates.size()) {
                this.batches.remove();
                this.nextCandidate = 0;
                this.finishedBatches++;
                continue;
            }

            Candidate candidate = batch.candidates.get(this.nextCandidate);
            if (candidate.round() > this.walk.lastRound()) {
                return true;
            }
            if (!this.isSettled(candidate)) {
                if (!batch.sightings.isDone()) {
                    return false;
                }
                Sighting sighting = batch.sightings.join()[this.nextCandidate];
                if (sighting.presence() == StructureChunks.Presence.NEEDS_CHUNK && !this.isLoaded(candidate)) {
                    return false;
                }
                this.note(this.walk, candidate, this.structureAt(candidate, sighting));
            }
            this.nextCandidate++;
        }
    }

    private void lookAhead(StructureWalk walk) {
        while (this.batches.size() < Math.min(MAX_BATCHES, this.finishedBatches + 1) && walk.hasNext()) {
            List<Candidate> candidates = new ArrayList<>(BATCH_SIZE);
            while (candidates.size() < BATCH_SIZE && walk.hasNext()) {
                candidates.add(walk.next());
            }
            this.batches.add(new Batch(candidates, this.chunks.look(candidates)));
        }
    }

    /** Whether its group has had its one place of the round. */
    private boolean isSettled(Candidate candidate) {
        return this.hit != null && this.hit.group() == candidate.group() && this.hit.round() == candidate.round();
    }

    private boolean isLoaded(Candidate candidate) {
        if (this.load == null) {
            this.load = this.chunks.load(candidate.chunk());
        }
        return switch (this.load.state()) {
            case RUNNING -> false;
            case SUCCESS -> true;
            case FAILED, CANCELLED -> throw new IllegalStateException("the structures in the chunk "
                    + candidate.chunk() + " can't be loaded");
        };
    }

    private @Nullable Holder<Structure> structureAt(Candidate candidate, Sighting sighting) {
        if (this.load == null) {
            return sighting.structure();
        }
        Holder<Structure> structure = this.chunks.startIn(candidate.chunk(), candidate.group().structures());
        this.load.close();
        this.load = null;
        return structure;
    }

    private void note(StructureWalk walk, Candidate candidate, @Nullable Holder<Structure> structure) {
        if (structure == null) {
            return;
        }

        this.hit = candidate;
        walk.noteHit(candidate);
        BlockPos pos = candidate.group().placement().getLocatePos(candidate.chunk());
        double distance = this.origin.distSqr(pos);
        if (distance < this.foundDistance) {
            this.foundDistance = distance;
            this.found = Pair.of(pos, structure);
        }
    }

    @Override
    public @Nullable Pair<BlockPos, Holder<Structure>> found() {
        return this.found;
    }

    @Override
    public void close() {
        this.chunks.close();
        this.batches.clear();
        if (this.load != null) {
            this.load.close();
            this.load = null;
        }
    }
}
