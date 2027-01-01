package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.decoration.OreLayer;
import com.synsenetwork.vanadium.decoration.OreLayerAccess;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Writes down what generation has made of some chunks, for the build's {@code CompareTerrainOrder}: a row per line,
 * with tabs between its columns. A layer is one row, by z and then x, with the length of each run of equal values. The
 * rows have no times, no UUIDs and no entities. Server thread.
 */
final class GenerationCapture {
    /** In the run's directory. */
    private static final Path FILE = Path.of("terrain-order.tsv");

    private static final int CHUNK_BLOCKS = 16;
    private static final int CHUNK_QUARTS = 4;

    private final ServerLevel level;
    private final Registry<Structure> structures;

    /** Of each block state that has been written. */
    private final Map<BlockState, String> names = new HashMap<>();

    GenerationCapture(ServerLevel level) {
        this.level = level;
        this.structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
    }

    /** What both worlds need to have in common, and what they don't. */
    void begin(String order) {
        String version = FabricLoader.getInstance().getModContainer("vanadium").orElseThrow().getMetadata()
                .getVersion().getFriendlyString();
        write(List.of("world\tseed " + this.level.getSeed() + ", Minecraft "
                + SharedConstants.getCurrentVersion().name() + ", Vanadium " + version, "order\t" + order));
    }

    /** In the order in which the chunks get to the step. */
    void noteFinished(ChunkStatus step, ChunkPos pos) {
        write(List.of("finished\t" + stepName(step) + "\t" + pos.x() + "\t" + pos.z()));
    }

    /** All that the comparison wants to know of the chunk after the step, but for its ores. */
    void writeChunk(ChunkStatus step, ChunkAccess chunk) {
        write(this.contents(step, chunk));
        write(this.pieces(step, chunk));
    }

    /** What the chunk itself has: its blocks, its biomes and its loot. */
    List<String> contents(ChunkStatus step, ChunkAccess chunk) {
        ChunkPos pos = chunk.getPos();
        List<String> rows = new ArrayList<>();
        BlockPos.MutableBlockPos block = new BlockPos.MutableBlockPos();
        for (int y = chunk.getMinY(); y <= chunk.getMaxY(); y++) {
            int blockY = y;
            rows.add(row("blocks", step, pos, y, layer(CHUNK_BLOCKS, cell -> this.name(chunk.getBlockState(
                    block.set(pos.getBlockX(cell % CHUNK_BLOCKS), blockY, pos.getBlockZ(cell / CHUNK_BLOCKS)))))));
        }

        int quartX = QuartPos.fromBlock(pos.getMinBlockX());
        int quartZ = QuartPos.fromBlock(pos.getMinBlockZ());
        for (int y = QuartPos.fromBlock(chunk.getMinY()); y <= QuartPos.fromBlock(chunk.getMaxY()); y++) {
            int quartY = y;
            rows.add(row("biomes", step, pos, QuartPos.toBlock(y), layer(CHUNK_QUARTS, cell -> chunk.getNoiseBiome(
                    quartX + cell % CHUNK_QUARTS, quartY, quartZ + cell / CHUNK_QUARTS).getRegisteredName())));
        }

        List<BlockPos> blockEntities = new ArrayList<>(chunk.getBlockEntitiesPos());
        blockEntities.sort(Comparator.naturalOrder());
        for (BlockPos blockEntity : blockEntities) {
            CompoundTag tag = chunk.getBlockEntityNbtForSaving(blockEntity, this.level.registryAccess());
            if (tag != null && tag.get(RandomizableContainer.LOOT_TABLE_TAG) != null) {
                rows.add(row("loot", step, pos, "[" + blockEntity.toShortString() + "]",
                        tag.get(RandomizableContainer.LOOT_TABLE_TAG) + " with the seed "
                                + tag.getLongOr(RandomizableContainer.LOOT_TABLE_SEED_TAG, 0)));
            }
        }
        return rows;
    }

    /** What the terrain's job has decided for this chunk. It is gone once the chunk has its features. */
    void writeOres(ChunkAccess chunk) {
        ChunkPos pos = chunk.getPos();
        OreLayer layer = ((OreLayerAccess) chunk).vanadium$oreLayer();
        check(layer != null && layer.size() > 0, () -> "no ores were decided with the terrain of " + pos);

        Map<BlockPos, BlockState> ores = new HashMap<>();
        layer.forEach((x, y, z, _, after) -> ores.put(new BlockPos(x, y, z), after));
        List<String> rows = new ArrayList<>();
        for (int y = chunk.getMinY(); y <= chunk.getMaxY(); y++) {
            int blockY = y;
            rows.add(row("ores", ChunkStatus.TERRAIN, pos, y, layer(CHUNK_BLOCKS, cell -> {
                BlockState ore = ores.get(new BlockPos(cell % CHUNK_BLOCKS, blockY, cell / CHUNK_BLOCKS));
                return ore == null ? "none" : this.name(ore);
            })));
        }
        write(rows);
    }

    /** Every piece of the structures that the chunk refers to. Their starts are up to eight chunks away. */
    private List<String> pieces(ChunkStatus step, ChunkAccess chunk) {
        StructurePieceSerializationContext context = StructurePieceSerializationContext.fromLevel(this.level);
        List<String> rows = new ArrayList<>();
        chunk.getAllReferences().forEach((structure, references) -> {
            for (long reference : references) {
                ChunkPos startPos = ChunkPos.unpack(reference);
                StructureStart start = this.start(structure, startPos);
                for (int i = 0; i < start.getPieces().size(); i++) {
                    StructurePiece piece = start.getPieces().get(i);
                    BoundingBox box = piece.getBoundingBox();
                    rows.add(row("pieces", step, chunk.getPos(), this.structures.getKey(structure) + " from "
                            + startPos + ", piece " + i, box.minX() + " " + box.minY() + " " + box.minZ() + " "
                            + box.maxX() + " " + box.maxY() + " " + box.maxZ() + " " + piece.createTag(context)));
                }
            }
        });
        // The chunk keeps its references in hash maps.
        rows.sort(null);
        return rows;
    }

    private StructureStart start(Structure structure, ChunkPos pos) {
        ChunkHolder holder = this.level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(pos.pack());
        ChunkAccess chunk =
                holder == null ? null : holder.getChunkIfPresentUnchecked(ChunkStatus.STRUCTURE_STARTS);
        StructureStart start = chunk == null ? null : chunk.getStartForStructure(structure);
        if (start == null || !start.isValid()) {
            throw new AssertionError("a chunk refers to " + this.structures.getKey(structure) + " at " + pos
                    + ", which is not there");
        }
        return start;
    }

    /** Also writes down what kind of block it is when it first comes up. */
    private String name(BlockState state) {
        String known = this.names.get(state);
        if (known != null) {
            return known;
        }

        String name = BlockStateParser.serialize(state);
        this.names.put(state, name);
        write(List.of("kind\t" + name + "\t" + kind(state)));
        return name;
    }

    /** The comparison counts what differs by these. */
    private static String kind(BlockState state) {
        if (state.isAir()) {
            return "air";
        }
        if (state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)) {
            return "trees";
        }
        if (state.getBlock() instanceof VegetationBlock) {
            return "plants";
        }
        return state.getBlock() instanceof LiquidBlock ? "fluids" : "other blocks";
    }

    private static String stepName(ChunkStatus step) {
        return BuiltInRegistries.CHUNK_STATUS.getKey(step).getPath();
    }

    /** @param width of the square, in values */
    private static String layer(int width, IntFunction<String> values) {
        StringBuilder runs = new StringBuilder();
        String value = values.apply(0);
        int length = 1;
        for (int cell = 1; cell < width * width; cell++) {
            String next = values.apply(cell);
            if (next.equals(value)) {
                length++;
                continue;
            }
            runs.append(length).append('*').append(value).append(' ');
            value = next;
            length = 1;
        }
        return runs.append(length).append('*').append(value).toString();
    }

    private static String row(String table, ChunkStatus step, ChunkPos pos, Object place, String value) {
        return table + "\t" + stepName(step) + "\t" + pos.x() + "\t" + pos.z() + "\t" + place + "\t" + value;
    }

    private static void write(List<String> rows) {
        try {
            Files.write(FILE, rows, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
