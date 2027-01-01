package com.synsenetwork.vanadium.integration;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What vanilla says the Nether or the End has at a place, worked out on the calling thread without a chunk: the biomes
 * from the biome source and the blocks from the columns that vanilla places structures by. Those columns are the noise
 * alone. Bedrock, surfaces and carvers come after it in the same step, so a solid block of the Nether may differ in
 * the ways that they allow. The End has none of them, and every block has to be the same. Server thread.
 */
final class NoiseReference {
    /** In chunks. Further from the origin than the void around the End's main island, and than anything else here. */
    private static final int FIRST_PLACE = 1000;

    /** In chunks. The terrain of one place needs nothing that is generated for the next. */
    private static final int PLACE_SPACING = 32;

    private static final int MAX_PLACES = 1024;

    /** In blocks, within a chunk. Meets each position between the points of the noise, which are 4 or 8 apart. */
    private static final int COLUMN_SPACING = 5;

    /** A nether fossil changes the noise around it, which the columns don't know. In chunks from where it starts. */
    private static final int FOSSIL_REACH = 2;

    private static final int CHUNK_BLOCKS = 16;
    private static final int CHUNK_QUARTS = 4;

    private final ServerLevel level;
    private final NoiseBasedChunkGenerator generator;
    private final NoiseGeneratorSettings settings;
    private final RandomState randomState;

    /** @param level the Nether or the End, with vanilla's generator */
    NoiseReference(ServerLevel level) {
        if (!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator noise)) {
            throw new AssertionError(level.dimension().identifier() + " has no terrain from noise");
        }

        this.level = level;
        this.generator = noise;
        this.settings = noise.generatorSettings().value();
        this.randomState = level.getChunkSource().randomState();
    }

    ServerLevel level() {
        return this.level;
    }

    /** For messages: a level's own string is the name of the world. */
    private String dimension() {
        return this.level.dimension().identifier().toString();
    }

    /** Chunks far from everything, whatever the seed is: with land in the End, and away from fossils in the Nether. */
    List<ChunkPos> findPlaces(int count) {
        List<ChunkPos> places = new ArrayList<>();
        for (int i = 0; i < MAX_PLACES && places.size() < count; i++) {
            ChunkPos place = new ChunkPos(FIRST_PLACE + i * PLACE_SPACING, FIRST_PLACE);
            if (this.level.dimension() == Level.END ? this.hasLand(place) : this.isAwayFromFossils(place)) {
                places.add(place);
            }
        }
        check(places.size() == count,
                () -> "only " + places.size() + " places of " + count + " in " + this.dimension());
        return places;
    }

    /** In one of the columns that {@link #checkBlocks} compares. */
    private boolean hasLand(ChunkPos place) {
        int height = this.generator.getBaseHeight(place.getBlockX(COLUMN_SPACING), place.getBlockZ(COLUMN_SPACING),
                Heightmap.Types.WORLD_SURFACE_WG, this.level, this.randomState);
        return height > this.level.getMinY();
    }

    /** The Nether's biomes are the same at every height. */
    private boolean isAwayFromFossils(ChunkPos place) {
        int quartX = QuartPos.fromBlock(place.getMinBlockX()) - FOSSIL_REACH * CHUNK_QUARTS;
        int quartZ = QuartPos.fromBlock(place.getMinBlockZ()) - FOSSIL_REACH * CHUNK_QUARTS;
        int width = (2 * FOSSIL_REACH + 1) * CHUNK_QUARTS;
        BiomeResolver biomes = this.biomes(quartX, 0, quartZ, width, 1);
        for (int x = quartX; x < quartX + width; x++) {
            for (int z = quartZ; z < quartZ + width; z++) {
                if (biomes.getNoiseBiome(x, 0, z).is(BiomeTags.HAS_NETHER_FOSSIL)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** All positions are in quarts, of 4 blocks each. */
    private BiomeResolver biomes(int minX, int minY, int minZ, int width, int height) {
        return this.generator.getBiomeSource().createResolverForChunk(
                this.randomState.createClimateSampler(SamplerContext.EMPTY_UNCACHED), minX, minY, minZ,
                width, height, width);
    }

    /** Every biome of the chunk. */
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
                    check(actual.equals(expected), () -> "the biome at " + block + " in " + this.dimension() + " is "
                            + actual.getRegisteredName() + " and not " + expected.getRegisteredName());
                }
            }
        }
    }

    /** Some columns of the chunk from bottom to top. Its step must be the terrain's: later ones change blocks. */
    void checkBlocks(ChunkAccess chunk) {
        BlockPos.MutableBlockPos block = new BlockPos.MutableBlockPos();
        int solid = 0;
        for (int x = 0; x < CHUNK_BLOCKS; x += COLUMN_SPACING) {
            for (int z = 0; z < CHUNK_BLOCKS; z += COLUMN_SPACING) {
                int blockX = chunk.getPos().getBlockX(x);
                int blockZ = chunk.getPos().getBlockZ(z);
                NoiseColumn column = this.generator.getBaseColumn(blockX, blockZ, this.level, this.randomState);

                for (int y = chunk.getMinY(); y <= chunk.getMaxY(); y++) {
                    BlockState noise = column.getBlock(y);
                    BlockState actual = chunk.getBlockState(block.set(blockX, y, blockZ));
                    boolean isSolid = noise == this.settings.defaultBlock();
                    solid += isSolid ? 1 : 0;
                    check(actual == noise || isSolid && this.mayReplaceSolid(actual, y), () -> "there is " + actual
                            + " at " + block + " in " + this.dimension() + ", where the noise has " + noise);
                }
            }
        }
        check(solid > 0, () -> "nothing solid to compare in " + chunk.getPos() + " of " + this.dimension());
    }

    /**
     * Whether a later part of the terrain's step can have put this where the noise has the default block. Bedrock is
     * certain at both ends of the Nether, and {@link #checkBedrock} asks for it.
     */
    private boolean mayReplaceSolid(BlockState actual, int y) {
        if (this.level.dimension() == Level.END) {
            return false;
        }

        // A carver leaves what the noise has in the open at this height, and the surface has lava there, too.
        BlockState open = y < this.settings.seaLevel() ? this.settings.defaultFluid() : Blocks.AIR.defaultBlockState();
        return actual == open || !actual.isAir() && actual.getFluidState().isEmpty();
    }

    /** The floor and the roof of the Nether, which the noise alone doesn't have. */
    void checkBedrock(ChunkAccess chunk) {
        int floor = this.generator.getMinY();
        int roof = floor + this.generator.getGenDepth() - 1;
        for (int x = 0; x < CHUNK_BLOCKS; x++) {
            for (int z = 0; z < CHUNK_BLOCKS; z++) {
                int blockX = chunk.getPos().getBlockX(x);
                int blockZ = chunk.getPos().getBlockZ(z);
                check(chunk.getBlockState(new BlockPos(blockX, floor, blockZ)).is(Blocks.BEDROCK)
                        && chunk.getBlockState(new BlockPos(blockX, roof, blockZ)).is(Blocks.BEDROCK),
                        () -> "no bedrock at x " + blockX + ", z " + blockZ + " in " + this.dimension());
            }
        }
    }
}
