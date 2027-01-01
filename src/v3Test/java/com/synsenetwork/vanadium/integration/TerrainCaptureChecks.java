package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.publication.AllocatedBytes;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A captured section has the same blocks as the chunk, whichever way vanilla packs them. {@link TerrainBlock#capture}
 * of each block that the chunk gives out is the reference. The sections are made for this and stand in the chunk only
 * during the check, so no block of the world changes.
 */
final class TerrainCaptureChecks {
    private static final int WIDTH = SectionPos.SECTION_SIZE;
    private static final int BLOCKS = WIDTH * WIDTH * WIDTH;

    /** Two above the lowest section of the world. */
    private static final int SECTION_INDEX = 2;

    /** With shapes that depend on the position, on the entity or reach out of their block. */
    private static final List<Block> MIXED = List.of(Blocks.STONE, Blocks.CAVE_AIR, Blocks.VOID_AIR, Blocks.BAMBOO,
            Blocks.POWDER_SNOW, Blocks.SCAFFOLDING, Blocks.WATER, Blocks.LAVA, Blocks.OAK_FENCE, Blocks.MOVING_PISTON);

    private final ServerLevel level;
    private final LevelChunk chunk;

    private TerrainCaptureChecks(ServerLevel level) {
        this.level = level;
        this.chunk = level.getChunk(-1, -1);
    }

    /** Server thread, outside of the tick of the level's chunks. Loads chunk -1 -1. */
    static void run(ServerLevel level) {
        TerrainCaptureChecks checks = new TerrainCaptureChecks(level);
        checks.checkOneBlock(Blocks.STONE);
        checks.checkOneBlock(Blocks.OAK_FENCE);
        checks.checkOneBlock(Blocks.POWDER_SNOW);
        checks.checkOneBlock(Blocks.BAMBOO);
        // Vanilla gives out plain air for a section without any other block.
        checks.checkOneBlock(Blocks.CAVE_AIR);

        PalettedContainer<BlockState> mixed = checks.states();
        for (int i = 0; i < BLOCKS; i++) {
            set(mixed, i, MIXED.get(i % MIXED.size()).defaultBlockState());
        }
        checks.checkMatches("mixed", mixed);

        // A list, maps, and ids of the whole registry.
        for (int different : new int[] {2, 16, 17, 200, 1000}) {
            PalettedContainer<BlockState> states = checks.states();
            for (int i = 0; i < BLOCKS; i++) {
                set(states, i, Block.stateById(i % different));
            }
            checks.checkMatches(different + " states", states);
        }
    }

    private PalettedContainer<BlockState> states() {
        return this.level.palettedContainerFactory().createForBlockStates();
    }

    private static void set(PalettedContainer<BlockState> states, int index, BlockState state) {
        states.set(index % WIDTH, index / (WIDTH * WIDTH), index / WIDTH % WIDTH, state);
    }

    private void checkOneBlock(Block block) {
        PalettedContainer<BlockState> states = new PalettedContainer<>(block.defaultBlockState(),
                this.level.palettedContainerFactory().blockStatesStrategy());
        check(states.bitsPerEntry() == 0, "a section of one block has entries");
        this.checkMatches(block.toString(), states);
    }

    private void checkMatches(String name, PalettedContainer<BlockState> states) {
        LevelChunkSection[] sections = this.chunk.getSections();
        LevelChunkSection before = sections[SECTION_INDEX];
        sections[SECTION_INDEX] = new LevelChunkSection(states, before.getBiomes());
        try {
            int sectionY = this.chunk.getSectionYFromSectionIndex(SECTION_INDEX);
            TerrainSection captured = TerrainSection.capture(this.level, this.chunk, sectionY);
            BlockPos origin = SectionPos.of(this.chunk.getPos(), sectionY).origin();
            for (BlockPos pos : BlockPos.betweenClosed(origin, origin.offset(WIDTH - 1, WIDTH - 1, WIDTH - 1))) {
                TerrainBlock expected =
                        TerrainBlock.capture(this.level, this.chunk, pos, this.chunk.getBlockState(pos));
                check(captured.block(pos.getX(), pos.getY(), pos.getZ()).equals(expected),
                        () -> "the copy of " + pos + " in a section of " + name + " differs from the world");
            }

            long bytes = AllocatedBytes.least(() -> TerrainSection.capture(this.level, this.chunk, sectionY));
            System.out.println("TERRAIN_CAPTURE section=\"" + name + "\" bytes=" + bytes);
        } finally {
            sections[SECTION_INDEX] = before;
        }
    }
}
