package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;

import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What vanilla says the Overworld has at a place, worked out on the calling thread from the seed alone: the biomes
 * from the biome source, and stone, caves and fluids from the columns that vanilla places structures by. It has noises
 * of its own, so it shares no cache with the chunks.
 *
 * <p>The columns are the noise. In the same step the surface and the carvers come after it, and they only change what
 * is solid. So each block that the noise leaves open has to be the same in the chunk. The exceptions are structures
 * that shape the ground and three biomes that build on top of it: {@link #isSuitable} avoids both. Server thread.
 */
final class OverworldReference {
    /** In blocks, within a chunk. Meets each position between the points of the noise, and both edges of the chunk. */
    private static final int COLUMN_SPACING = 5;

    private static final int CHUNK_BLOCKS = 16;
    private static final int CHUNK_QUARTS = 4;

    private final ServerLevel level;
    private final NoiseBasedChunkGenerator generator;
    private final BlockState stone;
    private final RandomState randomState;

    /** Those with a structure that changes the noise around it. */
    private final List<Holder<StructureSet>> shapingStructures = new ArrayList<>();

    OverworldReference(ServerLevel level) {
        if (!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator noise)
                || !noise.stable(NoiseGeneratorSettings.OVERWORLD)) {
            throw new AssertionError("the world is not the fixture's normal one");
        }

        NoiseGeneratorSettings settings = noise.generatorSettings().value();
        this.level = level;
        this.generator = noise;
        this.stone = settings.defaultBlock();
        this.randomState = RandomState.create(level.registryAccess().lookupOrThrow(Registries.NOISE),
                level.getSeed(), settings);

        for (Holder<StructureSet> set : level.getChunkSource().getGeneratorState().possibleStructureSets()) {
            if (set.value().structures().stream().anyMatch(entry ->
                    entry.structure().value().terrainAdaptation() != TerrainAdjustment.NONE)) {
                this.shapingStructures.add(set);
            }
        }
    }

    /** Whether the chunk has a cave in one of the compared columns, and nothing that the columns don't know. */
    boolean isSuitable(ChunkPos pos) {
        return !this.mayHaveShapingStructure(pos) && !this.hasRaisedSurface(pos) && this.hasCave(pos);
    }

    /** By the grid that vanilla places them on. The biome may still refuse the structure there. */
    private boolean mayHaveShapingStructure(ChunkPos pos) {
        ChunkGeneratorStructureState structures = this.level.getChunkSource().getGeneratorState();
        for (Holder<StructureSet> set : this.shapingStructures) {
            if (structures.hasStructureChunkInRange(set, pos.x(), pos.z(), ChunkStatus.MAX_STRUCTURE_DISTANCE)) {
                return true;
            }
        }
        return false;
    }

    /** Icebergs and the pillars of eroded badlands stand where the noise has air or water. */
    private boolean hasRaisedSurface(ChunkPos pos) {
        // Vanilla blurs the borders between biomes, so the chunk's surface can have one from just outside of it.
        int minX = QuartPos.fromBlock(pos.getMinBlockX()) - 1;
        int minZ = QuartPos.fromBlock(pos.getMinBlockZ()) - 1;
        int width = CHUNK_QUARTS + 2;
        int minY = QuartPos.fromBlock(this.level.getMinY());
        int height = QuartPos.fromBlock(this.level.getHeight());
        BiomeResolver biomes = this.biomes(minX, minY, minZ, width, height);

        for (int x = minX; x < minX + width; x++) {
            for (int z = minZ; z < minZ + width; z++) {
                for (int y = minY; y < minY + height; y++) {
                    Holder<Biome> biome = biomes.getNoiseBiome(x, y, z);
                    if (biome.is(Biomes.ERODED_BADLANDS) || biome.is(Biomes.FROZEN_OCEAN)
                            || biome.is(Biomes.DEEP_FROZEN_OCEAN)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Something open below stone. */
    private boolean hasCave(ChunkPos pos) {
        for (int x = 0; x < CHUNK_BLOCKS; x += COLUMN_SPACING) {
            for (int z = 0; z < CHUNK_BLOCKS; z += COLUMN_SPACING) {
                NoiseColumn column = this.column(pos.getBlockX(x), pos.getBlockZ(z));
                boolean isBelowStone = false;
                for (int y = this.level.getMaxY(); y >= this.level.getMinY(); y--) {
                    boolean isStone = column.getBlock(y) == this.stone;
                    if (isBelowStone && !isStone) {
                        return true;
                    }
                    isBelowStone |= isStone;
                }
            }
        }
        return false;
    }

    private NoiseColumn column(int blockX, int blockZ) {
        return this.generator.getBaseColumn(blockX, blockZ, this.level, this.randomState);
    }

    /** All positions and sizes are in quarts, of 4 blocks each. */
    private BiomeResolver biomes(int minX, int minY, int minZ, int width, int height) {
        return this.generator.getBiomeSource().createResolverForChunk(
                this.randomState.createClimateSampler(SamplerContext.EMPTY_UNCACHED), minX, minY, minZ,
                width, height, width);
    }

    /** Every biome of the chunk, which no later step changes. */
    void checkBiomes(ChunkAccess chunk) {
        int minX = QuartPos.fromBlock(chunk.getPos().getMinBlockX());
        int minY = QuartPos.fromBlock(chunk.getMinY());
        int minZ = QuartPos.fromBlock(chunk.getPos().getMinBlockZ());
        int height = QuartPos.fromBlock(chunk.getHeight());
        BiomeResolver biomes = this.biomes(minX, minY, minZ, CHUNK_QUARTS, height);

        for (int x = minX; x < minX + CHUNK_QUARTS; x++) {
            for (int z = minZ; z < minZ + CHUNK_QUARTS; z++) {
                for (int y = minY; y < minY + height; y++) {
                    Holder<Biome> expected = biomes.getNoiseBiome(x, y, z);
                    Holder<Biome> actual = chunk.getNoiseBiome(x, y, z);
                    BlockPos block = new BlockPos(QuartPos.toBlock(x), QuartPos.toBlock(y), QuartPos.toBlock(z));
                    check(actual.equals(expected), () -> "the biome at " + block + " is "
                            + actual.getRegisteredName() + " and not " + expected.getRegisteredName());
                }
            }
        }
    }

    /** Some columns of a {@linkplain #isSuitable suitable} chunk from top to bottom, right after the terrain's step. */
    void checkTerrain(ChunkAccess chunk) {
        check(chunk.getPersistedStatus() == ChunkStatus.TERRAIN,
                () -> "the chunk " + chunk.getPos() + " is at the step " + chunk.getPersistedStatus());

        BlockPos.MutableBlockPos block = new BlockPos.MutableBlockPos();
        int solid = 0;
        int carved = 0;
        for (int x = 0; x < CHUNK_BLOCKS; x += COLUMN_SPACING) {
            for (int z = 0; z < CHUNK_BLOCKS; z += COLUMN_SPACING) {
                int blockX = chunk.getPos().getBlockX(x);
                int blockZ = chunk.getPos().getBlockZ(z);
                NoiseColumn column = this.column(blockX, blockZ);

                for (int y = chunk.getMinY(); y <= chunk.getMaxY(); y++) {
                    BlockState noise = column.getBlock(y);
                    BlockState actual = chunk.getBlockState(block.set(blockX, y, blockZ));
                    if (noise == this.stone) {
                        solid++;
                        carved += actual.isAir() || !actual.getFluidState().isEmpty() ? 1 : 0;
                    } else {
                        check(actual == noise, () -> "there is " + actual + " at " + block + ", where the noise has "
                                + noise);
                    }
                }

                check(chunk.getBlockState(block.set(blockX, chunk.getMinY(), blockZ)).is(Blocks.BEDROCK),
                        () -> "no bedrock at " + block);
            }
        }

        // Carvers cut tunnels. They don't clear a chunk.
        int solidBlocks = solid;
        int carvedBlocks = carved;
        check(carved < solid / 2, () -> carvedBlocks + " of " + solidBlocks + " solid blocks are missing in "
                + chunk.getPos());
    }
}
