package com.synsenetwork.vanadium.randomtick;

import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Copies vanilla's own block storage, in each of the ways in which that packs its blocks. */
final class PackedSectionTest {
    private static TickingBlocks blocks;

    private final StatesRecorder recorder = new StatesRecorder();

    @BeforeAll
    static void registerBlocks() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        blocks = TickingBlocks.ofRegisteredBlocks();
    }

    private static PalettedContainer<BlockState> filledWith(Block block) {
        return new PalettedContainer<>(block.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
    }

    private TickingSpots spots(PalettedContainer<BlockState> states) {
        return this.recorder.record(states).spots(blocks);
    }

    private static boolean isTicking(BlockState state) {
        return state.isRandomlyTicking() || state.getFluidState().isRandomlyTicking();
    }

    /** Asks vanilla for each block in the order of the positions. */
    private void assertFindsAll(PalettedContainer<BlockState> states) {
        List<Integer> expected = new ArrayList<>();
        for (int position = 0; position < TickingSpots.BLOCKS; position++) {
            if (isTicking(states.get(position & SectionPos.SECTION_MASK, position >> 8,
                    position >> 4 & SectionPos.SECTION_MASK))) {
                expected.add(position);
            }
        }

        TickingSpots spots = this.spots(states);
        List<Integer> found = new ArrayList<>();
        for (int i = 0; i < spots.count(); i++) {
            found.add(spots.position(i));
        }
        assertEquals(expected, found);
    }

    @Test
    void blocksAndFluidsWithRandomTicksAreKnown() {
        assertTrue(blocks.isTicking(Block.getId(Blocks.GRASS_BLOCK.defaultBlockState())));
        assertTrue(blocks.isTicking(Block.getId(Blocks.LAVA.defaultBlockState())));
        assertTrue(blocks.isTicking(Block.getId(Blocks.WHEAT.defaultBlockState())));
        BlockState ripe = Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, CropBlock.MAX_AGE);
        for (BlockState state : List.of(ripe, Blocks.WATER.defaultBlockState(), Blocks.STONE.defaultBlockState(),
                Blocks.AIR.defaultBlockState())) {
            assertFalse(blocks.isTicking(Block.getId(state)), () -> state + " has no random ticks");
        }
    }

    @Test
    void aSectionOfOneBlockNeedsNoList() {
        assertSame(TickingSpots.ALL, this.spots(filledWith(Blocks.LAVA)));
        assertSame(TickingSpots.NONE, this.spots(filledWith(Blocks.STONE)));
    }

    @Test
    void everyPackingGivesTheSamePositions() {
        Random random = new Random(26);
        // A list of 16, a map of more, and state ids without a palette.
        for (int kinds : new int[] {2, 16, 40, 200, 1000}) {
            PalettedContainer<BlockState> states = filledWith(Blocks.AIR);
            for (int i = 0; i < TickingSpots.BLOCKS; i++) {
                BlockState state = switch (random.nextInt(8)) {
                    case 0 -> Blocks.GRASS_BLOCK.defaultBlockState();
                    case 1 -> Blocks.LAVA.defaultBlockState();
                    default -> Block.stateById(random.nextInt(kinds));
                };
                states.set(i & SectionPos.SECTION_MASK, i >> 8, i >> 4 & SectionPos.SECTION_MASK, state);
            }
            this.assertFindsAll(states);
        }
    }

    /** The recorder is used for the next section while a worker has the copy. */
    @Test
    void aCopyDoesNotChange() {
        PalettedContainer<BlockState> states = filledWith(Blocks.STONE);
        states.set(3, 5, 7, Blocks.GRASS_BLOCK.defaultBlockState());
        PackedSection copy = this.recorder.record(states);

        states.set(3, 5, 7, Blocks.STONE.defaultBlockState());
        assertEquals(0, this.spots(states).count());
        TickingSpots spots = copy.spots(blocks);
        assertEquals(1, spots.count());
        assertEquals(5 << 8 | 7 << 4 | 3, spots.position(0));
    }
}
