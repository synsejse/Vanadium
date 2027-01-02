package com.synsenetwork.vanadium.locate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * The chunks at which vanilla's {@code ChunkGenerator.findNearestMapStructure} looks, one at a time and in its order.
 * First come the places in rings of each group, the nearest first. Then come the grids in rounds: the square of cells
 * around the origin grows by one in each round, and every group has its edge looked at before the next one.
 *
 * <p>Vanilla goes through the places in rings in the order of their list and skips those that are farther than what it
 * has found. The first hit of the sorted ones is the same place, also if several are equally far. One thread at a time.
 */
final class StructureWalk {
    /** Vanilla's for {@code /locate structure}, in cells of a grid. */
    static final int RADIUS = 100;

    /** The round of all places in rings, before those of the grids. */
    static final int RINGS = -1;

    /** The height in blocks from which vanilla measures the distance to a place in rings. */
    private static final int RING_HEIGHT = 32;

    /** In blocks within a chunk, for the same. */
    private static final int RING_OFFSET = 8;

    /** The level's placement lookup, separate from the block lookups a worker can call. */
    @FunctionalInterface
    interface Placements {
        List<StructurePlacement> of(Holder<Structure> structure);
    }

    /** Already computed positions. Looking them up must never start a wait for generation. */
    @FunctionalInterface
    interface RingPositions {
        @Nullable List<ChunkPos> of(ConcentricRingsStructurePlacement placement);
    }

    /**
     * Wanted structures that share their places.
     *
     * @param structures in the order in which vanilla asks for them
     */
    record Group(StructurePlacement placement, List<Holder<Structure>> structures) {
    }

    /**
     * @param round {@link #RINGS} or the distance from the origin, in cells. One place at most counts for each group
     *              in each round
     */
    record Candidate(Group group, int round, ChunkPos chunk) {
    }

    private final Queue<Candidate> rings = new ArrayDeque<>();
    private final List<Group> grids = new ArrayList<>();
    private final long seed;

    /** In chunks. */
    private final int originX;
    private final int originZ;

    /** The next cell, from the origin, and whose grid it is in. */
    private int cellX;
    private int cellZ;
    private int grid;
    private int round;

    /** No grid is looked at after this round. */
    private int lastRound = RADIUS;

    /**
     * @param origin        in blocks
     * @param ringPositions what the level knows, or null for a placement that it doesn't have
     */
    StructureWalk(BlockPos origin, List<Group> groups, long seed, RingPositions ringPositions) {
        this.seed = seed;
        this.originX = SectionPos.blockToSectionCoord(origin.getX());
        this.originZ = SectionPos.blockToSectionCoord(origin.getZ());
        for (Group group : groups) {
            if (!(group.placement instanceof ConcentricRingsStructurePlacement placement)) {
                this.grids.add(group);
                continue;
            }

            List<ChunkPos> positions = ringPositions.of(placement);
            if (positions == null) {
                throw new IllegalStateException("the level has no positions for a placement in rings");
            }
            positions.stream().sorted(Comparator.comparingDouble(chunk -> ringDistance(origin, chunk)))
                    .forEach(chunk -> this.rings.add(new Candidate(group, RINGS, chunk)));
        }
    }

    /**
     * Puts the structures together that share a placement. Those that vanilla doesn't look for are left out, so the
     * result is empty if it would find nothing.
     *
     * @param placements of a structure, as far as the level has them
     */
    static List<Group> group(Iterable<Holder<Structure>> structures, Placements placements) {
        Map<StructurePlacement, Set<Holder<Structure>>> byPlacement = new LinkedHashMap<>();
        for (Holder<Structure> structure : structures) {
            for (StructurePlacement placement : placements.of(structure)) {
                if (placement instanceof ConcentricRingsStructurePlacement
                        || placement instanceof RandomSpreadStructurePlacement) {
                    byPlacement.computeIfAbsent(placement, _ -> new LinkedHashSet<>()).add(structure);
                }
            }
        }

        List<Group> groups = new ArrayList<>(byPlacement.size());
        byPlacement.forEach((placement, wanted) -> groups.add(new Group(placement, List.copyOf(wanted))));
        return groups;
    }

    private static double ringDistance(BlockPos origin, ChunkPos chunk) {
        return new BlockPos(SectionPos.sectionToBlockCoord(chunk.x(), RING_OFFSET), RING_HEIGHT,
                SectionPos.sectionToBlockCoord(chunk.z(), RING_OFFSET)).distSqr(origin);
    }

    boolean hasNext() {
        return !this.rings.isEmpty() || !this.grids.isEmpty() && this.round <= this.lastRound;
    }

    /** Only if there {@linkplain #hasNext is} one. */
    Candidate next() {
        Candidate ring = this.rings.poll();
        if (ring != null) {
            return ring;
        }

        Group group = this.grids.get(this.grid);
        RandomSpreadStructurePlacement placement = (RandomSpreadStructurePlacement) group.placement;
        Candidate candidate = new Candidate(group, this.round, placement.getPotentialStructureChunk(this.seed,
                this.originX + placement.spacing() * this.cellX, this.originZ + placement.spacing() * this.cellZ));
        this.stepOn();
        return candidate;
    }

    private void stepOn() {
        if (this.cellZ < this.round) {
            // Between the first and the last column only the two ends are on the edge.
            this.cellZ += Math.abs(this.cellX) == this.round ? 1 : 2 * this.round;
        } else if (this.cellX < this.round) {
            this.cellX++;
            this.cellZ = -this.round;
        } else {
            this.nextGrid();
        }
    }

    private void nextGrid() {
        this.grid++;
        if (this.grid == this.grids.size()) {
            this.grid = 0;
            this.round++;
        }
        this.cellX = -this.round;
        this.cellZ = -this.round;
    }

    /** Leaves out what can't count any more once there is a structure at this place. */
    void noteHit(Candidate hit) {
        if (hit.round == RINGS) {
            return;
        }
        this.lastRound = hit.round;
        if (this.round == hit.round && this.grids.get(this.grid) == hit.group) {
            this.nextGrid();
        }
    }

    /** The last round that counts. Places in later ones may have been given out already. */
    int lastRound() {
        return this.lastRound;
    }
}
