package com.synsenetwork.vanadium.light;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Five by five chunks around the origin, three sections high, which a {@link LightSolver} and vanilla's own light
 * engines both light. Only the sections of the inner three by three chunks have all their neighbours.
 */
final class LightWorld implements LightChunkGetter, LightView {
    static final int MIN_SECTION_Y = -2;
    static final int MAX_SECTION_Y = 0;
    static final int MIN_Y = MIN_SECTION_Y * SectionPos.SECTION_SIZE;
    static final int HEIGHT = (MAX_SECTION_Y - MIN_SECTION_Y + 1) * SectionPos.SECTION_SIZE;

    /** The first and last block along x and z. */
    static final int MIN_BLOCK = -2 * SectionPos.SECTION_SIZE;
    static final int MAX_BLOCK = 3 * SectionPos.SECTION_SIZE - 1;

    static final LightMaterials MATERIALS;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        MATERIALS = LightMaterials.ofRegisteredBlocks();
    }

    private final Map<ChunkPos, Chunk> chunks = new HashMap<>();
    private final Map<SectionPos, LightSection> sections = new HashMap<>();

    LightWorld() {
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                this.chunks.put(new ChunkPos(x, z), new Chunk(x, z));
            }
        }
    }

    /** Changes a block, and the inputs of the solver as a server would that captured them before. */
    void set(int x, int y, int z, BlockState state) {
        this.place(x, y, z, state);
        this.sections.computeIfPresent(SectionPos.of(new BlockPos(x, y, z)),
                (pos, section) -> section.with(x, y, z, state, MATERIALS));
    }

    /** Changes all blocks between two corners, both included. The sections are captured again. */
    void fill(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, BlockState state) {
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    this.place(x, y, z, state);
                }
            }
        }
        this.sections.clear();
    }

    private void place(int x, int y, int z, BlockState state) {
        Chunk chunk = this.chunkAt(x, z);
        chunk.blocks[Chunk.index(x, y, z)] = state;
        chunk.sources.update(chunk, x & 15, y, z & 15);
    }

    int lowestSourceY(int x, int z) {
        return this.chunkAt(x, z).sources.getLowestSourceY(x & 15, z & 15);
    }

    private Chunk chunkAt(int x, int z) {
        return this.chunks.get(new ChunkPos(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z)));
    }

    /** Solves every section with all its neighbours and compares each level to those of vanilla's engines. */
    Map<SectionPos, SolvedLight> solveLikeVanilla(LightSolver solver) {
        LevelLightEngine vanilla = this.vanillaLight();
        Map<SectionPos, SolvedLight> solved = new HashMap<>();
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                for (int y = MIN_SECTION_Y - 1; y <= MAX_SECTION_Y + 1; y++) {
                    SectionPos pos = SectionPos.of(x, y, z);
                    SectionLight block = solver.solveBlock(this, x, y, z);
                    SectionLight sky = solver.solveSky(this, x, y, z);
                    assertSame(vanilla, LightLayer.BLOCK, pos, block);
                    assertSame(vanilla, LightLayer.SKY, pos, sky);
                    solved.put(pos, new SolvedLight(block, sky));
                }
            }
        }
        return solved;
    }

    record SolvedLight(SectionLight block, SectionLight sky) {
    }

    private static void assertSame(LevelLightEngine vanilla, LightLayer layer, SectionPos section,
                                   @Nullable SectionLight solved) {
        assertNotNull(solved, () -> layer + " of " + section + " has all inputs");
        DataLayer levels = solved.toDataLayer();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int y = 0; y < SectionPos.SECTION_SIZE; y++) {
            for (int z = 0; z < SectionPos.SECTION_SIZE; z++) {
                for (int x = 0; x < SectionPos.SECTION_SIZE; x++) {
                    pos.set(section.minBlockX() + x, section.minBlockY() + y, section.minBlockZ() + z);
                    int expected = vanilla.getLayerListener(layer).getLightValue(pos);
                    assertEquals(expected, levels.get(x, y, z), () -> layer + " at " + pos.toShortString());
                    assertEquals(expected, solved.level(x, y, z), () -> layer + " at " + pos.toShortString());
                }
            }
        }
    }

    /** Lights the whole world from nothing. */
    private LevelLightEngine vanillaLight() {
        LevelLightEngine engine = new LevelLightEngine(this, true, true);
        // Vanilla stores no light far from blocks and guesses it, so let it take all sections for filled.
        for (ChunkPos chunk : this.chunks.keySet()) {
            for (int y = MIN_SECTION_Y; y <= MAX_SECTION_Y; y++) {
                engine.updateSectionStatus(SectionPos.of(chunk, y), false);
            }
        }
        for (ChunkPos chunk : this.chunks.keySet()) {
            engine.propagateLightSources(chunk);
        }
        engine.runLightUpdates();
        return engine;
    }

    @Override
    public @Nullable LightSection section(int sectionX, int sectionY, int sectionZ) {
        Chunk chunk = this.chunks.get(new ChunkPos(sectionX, sectionZ));
        if (chunk == null) {
            return null;
        }
        if (sectionY < MIN_SECTION_Y || sectionY > MAX_SECTION_Y) {
            return LightSection.AIR;
        }
        int minY = SectionPos.sectionToBlockCoord(sectionY);
        return this.sections.computeIfAbsent(SectionPos.of(sectionX, sectionY, sectionZ), pos ->
                LightSection.fill(MATERIALS, (x, y, z) -> chunk.blocks[Chunk.index(x, minY + y, z)]));
    }

    @Override
    public @Nullable SkySources sky(int chunkX, int chunkZ) {
        Chunk chunk = this.chunks.get(new ChunkPos(chunkX, chunkZ));
        return chunk == null ? null : SkySources.of(chunk.sources);
    }

    @Override
    public @Nullable LightChunk getChunkForLighting(int x, int z) {
        return this.chunks.get(new ChunkPos(x, z));
    }

    @Override
    public BlockGetter getLevel() {
        return this.chunks.get(new ChunkPos(0, 0));
    }

    /** As in vanilla, only a position's place in the chunk counts. */
    private static final class Chunk implements LightChunk {
        private final int chunkX;
        private final int chunkZ;
        private final BlockState[] blocks = new BlockState[256 * HEIGHT];
        private final ChunkSkyLightSources sources = new ChunkSkyLightSources(this);

        private Chunk(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            Arrays.fill(this.blocks, Blocks.AIR.defaultBlockState());
        }

        private static int index(int x, int y, int z) {
            return (y - MIN_Y) * 256 + (z & 15) * 16 + (x & 15);
        }

        @Override
        public void findBlockLightSources(BiConsumer<BlockPos, BlockState> consumer) {
            for (int index = 0; index < this.blocks.length; index++) {
                if (this.blocks[index].getLightEmission() > 0) {
                    consumer.accept(new BlockPos(this.chunkX * 16 + (index & 15), MIN_Y + index / 256,
                            this.chunkZ * 16 + (index >> 4 & 15)), this.blocks[index]);
                }
            }
        }

        @Override
        public ChunkSkyLightSources getSkyLightSources() {
            return this.sources;
        }

        @Override
        public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return this.isOutsideBuildHeight(pos)
                    ? Blocks.AIR.defaultBlockState()
                    : this.blocks[index(pos.getX(), pos.getY(), pos.getZ())];
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return this.getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return HEIGHT;
        }

        @Override
        public int getMinY() {
            return MIN_Y;
        }
    }
}
