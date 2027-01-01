package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Finds two neighbouring chunks that share a piece of a structure, far from where the structure starts. The place
 * follows from the seed alone, and no chunk of the level is generated for it. Any thread.
 */
final class StructureBorders {
    /** In cells of the placement's grid. */
    private static final int MAX_CELLS = 4000;

    private final ServerLevel level;

    StructureBorders(ServerLevel level) {
        this.level = level;
    }

    /**
     * The first such pair from the chunk to the east, the one with the lower coordinates first.
     *
     * @param set one that is placed on a grid
     */
    List<ChunkPos> find(ResourceKey<StructureSet> set, int chunkX, int chunkZ) {
        Holder<StructureSet> structures =
                this.level.registryAccess().lookupOrThrow(Registries.STRUCTURE_SET).getOrThrow(set);
        RandomSpreadStructurePlacement placement =
                (RandomSpreadStructurePlacement) structures.value().placement();
        ChunkGeneratorStructureState state = this.level.getChunkSource().getGeneratorState();

        for (int cell = 0; cell < MAX_CELLS; cell++) {
            ChunkPos pos = placement.getPotentialStructureChunk(this.level.getSeed(),
                    chunkX + cell * placement.spacing(), chunkZ);
            if (!placement.isStructureChunk(state, pos.x(), pos.z())) {
                continue;
            }

            ProtoChunk chunk = this.createStructures(state, pos);
            for (StructureSet.StructureSelectionEntry entry : structures.value().structures()) {
                Structure structure = entry.structure().value();
                StructureStart start = chunk.getStartForStructure(structure);
                List<ChunkPos> border = start == null || !start.isValid() ? null : farthestBorder(start);
                if (border != null) {
                    return border;
                }
            }
        }
        throw new AssertionError("no structure of " + set.identifier() + " crosses a border between chunks");
    }

    /** By all of vanilla's step, on a chunk that is in no level. */
    private ProtoChunk createStructures(ChunkGeneratorStructureState state, ChunkPos pos) {
        ProtoChunk chunk = new ProtoChunk(pos, UpgradeData.EMPTY, this.level,
                this.level.palettedContainerFactory(), null);
        this.level.getChunkSource().getGenerator().createStructures(this.level.registryAccess(), state,
                this.level.structureManager(), chunk, this.level.getServer().getStructureTemplateManager(),
                this.level.dimension());
        return chunk;
    }

    /** Null if each piece is within one chunk. Chunks too far away don't know of the structure. */
    private static @Nullable List<ChunkPos> farthestBorder(StructureStart start) {
        List<ChunkPos> farthest = null;
        int farthestDistance = -1;
        for (StructurePiece piece : start.getPieces()) {
            BoundingBox box = piece.getBoundingBox();
            ChunkPos lowest = new ChunkPos(SectionPos.blockToSectionCoord(box.minX()),
                    SectionPos.blockToSectionCoord(box.minZ()));
            ChunkPos east = new ChunkPos(lowest.x() + 1, lowest.z());
            ChunkPos south = new ChunkPos(lowest.x(), lowest.z() + 1);
            ChunkPos neighbour;
            if (box.maxX() >= east.getMinBlockX()) {
                neighbour = east;
            } else if (box.maxZ() >= south.getMinBlockZ()) {
                neighbour = south;
            } else {
                continue;
            }

            int distance = Math.max(start.getChunkPos().getChessboardDistance(lowest),
                    start.getChunkPos().getChessboardDistance(neighbour));
            if (distance > farthestDistance && distance <= ChunkStatus.MAX_STRUCTURE_DISTANCE) {
                farthest = List.of(lowest, neighbour);
                farthestDistance = distance;
            }
        }
        return farthest;
    }
}
