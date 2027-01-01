package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/** A {@link LightWorld} with a floor as the inputs of {@link LightTurns}. Lets a test take a chunk away. */
final class TestLightInputs implements LightInputs {
    /** The y of the floor. */
    static final int FLOOR = -20;

    final LightWorld blocks = new LightWorld();
    @Nullable ChunkPos missing;
    private final boolean hasSky;

    TestLightInputs(boolean hasSky) {
        this.hasSky = hasSky;
        this.fillLayer(FLOOR, Blocks.STONE.defaultBlockState());
    }

    /** Changes all blocks at a height, without the light. */
    void fillLayer(int y, BlockState state) {
        this.blocks.fill(LightWorld.MIN_BLOCK, y, LightWorld.MIN_BLOCK, LightWorld.MAX_BLOCK, y,
                LightWorld.MAX_BLOCK, state);
    }

    BlockState state(BlockPos pos) {
        return this.blocks.getChunkForLighting(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ())).getBlockState(pos);
    }

    @Override
    public boolean hasSky() {
        return this.hasSky;
    }

    /** The blocks that change here have all sections that matter, also at the edge of the small world. */
    @Override
    public boolean areLit(LongSet chunks) {
        return this.missing == null || !chunks.contains(this.missing.pack());
    }

    /** All are, so that one pump begins with every job, however slow the machine is. */
    @Override
    public LightSection known(int sectionX, int sectionY, int sectionZ) {
        LightSection section = this.blocks.section(sectionX, sectionY, sectionZ);
        assertNotNull(section, () -> "the world is too small for " + sectionX + " " + sectionY + " " + sectionZ);
        return section;
    }

    @Override
    public LightSection copy(int sectionX, int sectionY, int sectionZ) {
        throw new AssertionError("every section is known");
    }

    @Override
    public SkySources sky(int chunkX, int chunkZ) {
        SkySources sources = this.blocks.sky(chunkX, chunkZ);
        assertNotNull(sources, () -> "the world is too small for chunk " + chunkX + " " + chunkZ);
        return sources;
    }
}
