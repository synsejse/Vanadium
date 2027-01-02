package com.synsenetwork.vanadium.locate;

import com.synsenetwork.vanadium.locate.StructureWalk.Candidate;
import com.synsenetwork.vanadium.locate.StructureWalk.Group;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.DimensionOriginStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.NetherFortressStructure;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The places and their order, next to the loops of {@code ChunkGenerator}. */
final class StructureWalkTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final Structure.StructureSettings SETTINGS = new Structure.StructureSettings(HolderSet.empty());
    private static final Holder<Structure> FORTRESS = Holder.direct(new NetherFortressStructure(SETTINGS));
    private static final Holder<Structure> STRONGHOLD = Holder.direct(new StrongholdStructure(SETTINGS));
    private static final long SEED = -7_283_411L;

    /** Negative, and not at the edge of its chunk. */
    private static final BlockPos ORIGIN = new BlockPos(-3, 64, -21);

    private static final RandomSpreadStructurePlacement WIDE =
            new RandomSpreadStructurePlacement(34, 8, RandomSpreadType.LINEAR, 10387312);
    private static final RandomSpreadStructurePlacement DENSE =
            new RandomSpreadStructurePlacement(5, 2, RandomSpreadType.TRIANGULAR, 77);
    private static final ConcentricRingsStructurePlacement RINGS =
            new ConcentricRingsStructurePlacement(32, 3, 4, HolderSet.empty());

    private static Group group(StructurePlacement placement) {
        return new Group(placement, List.of(FORTRESS));
    }

    private static StructureWalk grids(BlockPos origin, Group... groups) {
        return new StructureWalk(origin, List.of(groups), SEED, _ -> {
            throw new AssertionError("there are no rings");
        });
    }

    private static List<Candidate> rest(StructureWalk walk) {
        List<Candidate> candidates = new ArrayList<>();
        while (walk.hasNext()) {
            candidates.add(walk.next());
        }
        return candidates;
    }

    /** The edge of one square, as vanilla's loops have it. */
    private static List<Candidate> edge(BlockPos origin, Group group, int radius) {
        RandomSpreadStructurePlacement placement = (RandomSpreadStructurePlacement) group.placement();
        int originX = SectionPos.blockToSectionCoord(origin.getX());
        int originZ = SectionPos.blockToSectionCoord(origin.getZ());
        List<Candidate> candidates = new ArrayList<>();
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (Math.abs(x) == radius || Math.abs(z) == radius) {
                    candidates.add(new Candidate(group, radius, placement.getPotentialStructureChunk(SEED,
                            originX + placement.spacing() * x, originZ + placement.spacing() * z)));
                }
            }
        }
        return candidates;
    }

    @Test
    void looksAtVanillasCellsInItsOrder() {
        Group wide = group(WIDE);
        Group dense = group(DENSE);
        for (BlockPos origin : List.of(ORIGIN, BlockPos.ZERO, new BlockPos(29_000_000, 0, -29_000_001))) {
            List<Candidate> expected = new ArrayList<>();
            for (int radius = 0; radius <= 100; radius++) {
                expected.addAll(edge(origin, wide, radius));
                expected.addAll(edge(origin, dense, radius));
            }
            assertEquals(expected, rest(grids(origin, wide, dense)));
        }
    }

    /** The origin of these distances is a block, and not the middle of its chunk. */
    @Test
    void beginsWithTheNearestPlaceInRings() {
        ChunkPos west = new ChunkPos(-11, 0);
        ChunkPos east = new ChunkPos(10, 0);
        ChunkPos near = new ChunkPos(-2, -3);
        Group rings = group(RINGS);
        Group wide = group(WIDE);
        // Equally far from both, so that their order in the list counts.
        BlockPos middle = new BlockPos(0, 90, 8);

        StructureWalk walk = new StructureWalk(middle, List.of(wide, rings), SEED, Map.of(RINGS,
                List.of(east, west, near))::get);
        assertEquals(new Candidate(rings, StructureWalk.RINGS, near), walk.next());
        assertEquals(new Candidate(rings, StructureWalk.RINGS, east), walk.next());
        assertEquals(new Candidate(rings, StructureWalk.RINGS, west), walk.next());
        assertEquals(edge(middle, wide, 0).getFirst(), walk.next());
    }

    @Test
    void endsWithTheRoundOfTheFirstHit() {
        Group wide = group(WIDE);
        Group dense = group(DENSE);
        StructureWalk walk = grids(ORIGIN, wide, dense);
        walk.next();
        walk.next();
        Candidate hit = walk.next();
        assertEquals(edge(ORIGIN, wide, 1).getFirst(), hit);

        walk.noteHit(hit);
        assertEquals(1, walk.lastRound());
        assertEquals(edge(ORIGIN, dense, 1), rest(walk), "the other group has its turn in the same round");
    }

    /** It was given out early, and its answer came when the walk was farther. */
    @Test
    void endsAtOnceAfterALateHit() {
        StructureWalk walk = grids(ORIGIN, group(DENSE));
        Candidate first = walk.next();
        for (int i = 0; i < 20; i++) {
            walk.next();
        }
        walk.noteHit(first);
        assertFalse(walk.hasNext());
    }

    /** Vanilla goes on with the grids, where something can be nearer. */
    @Test
    void goesOnAfterAHitInRings() {
        StructureWalk walk = new StructureWalk(ORIGIN, List.of(group(RINGS), group(WIDE)), SEED,
                _ -> List.of(ChunkPos.ZERO));
        walk.noteHit(walk.next());
        assertEquals(StructureWalk.RADIUS, walk.lastRound());
        assertTrue(walk.hasNext());
    }

    @Test
    void failsWithoutPositions() {
        List<Group> groups = List.of(group(RINGS));
        assertThrows(IllegalStateException.class, () -> new StructureWalk(ORIGIN, groups, SEED, _ -> null));
    }

    @Test
    void groupsStructuresByTheirPlacement() {
        Map<Holder<Structure>, List<StructurePlacement>> placements = Map.of(
                STRONGHOLD, List.of(DimensionOriginStructurePlacement.INSTANCE, WIDE),
                FORTRESS, List.of(RINGS, WIDE, WIDE));
        assertEquals(List.of(new Group(WIDE, List.of(STRONGHOLD, FORTRESS)), new Group(RINGS, List.of(FORTRESS))),
                StructureWalk.group(List.of(STRONGHOLD, FORTRESS), placements::get));
        assertTrue(StructureWalk.group(List.of(STRONGHOLD),
                _ -> List.of(DimensionOriginStructurePlacement.INSTANCE)).isEmpty());
    }
}
