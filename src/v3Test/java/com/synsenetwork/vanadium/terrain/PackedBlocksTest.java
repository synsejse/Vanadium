package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.publication.AllocatedBytes;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO.PackedData;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reads vanilla's own block storage in each width with a palette. Vanilla's read of each block is the reference. */
final class PackedBlocksTest {
    private static final int BLOCKS = 4096;

    /** At negative coordinates, where a wrong conversion shows. */
    private static final int SECTION_X = -1;
    private static final int SECTION_Y = -2;
    private static final int SECTION_Z = -3;

    private static Strategy<BlockState> strategy;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
    }

    private static PalettedContainer<BlockState> airSection() {
        return new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
    }

    /** @param index by y, z and then x */
    private static void set(PalettedContainer<BlockState> states, int index, BlockState state) {
        states.set(index & 15, index >> 8, index >> 4 & 15, state);
    }

    private static TerrainBlock block(BlockPos pos, BlockState state) {
        return new TerrainBlock(Block.getId(state),
                CollisionShape.of(state.getCollisionShape(EmptyBlockGetter.INSTANCE, pos)), ShapeDependence.NONE);
    }

    private static TerrainSection capture(PalettedContainer<BlockState> states, PackedBlocks.BlockCapture capture) {
        return TerrainSection.fillPages(SECTION_X, SECTION_Y, SECTION_Z, PackedBlocks.of(states, capture));
    }

    private static TerrainSection readEachBlock(PalettedContainer<BlockState> states) {
        return TerrainSection.fill(SECTION_X, SECTION_Y, SECTION_Z,
                (x, y, z) -> block(new BlockPos(x, y, z), states.get(x & 15, y & 15, z & 15)));
    }

    private static void assertSameBlocks(TerrainSection expected, TerrainSection actual) {
        for (int i = 0; i < BLOCKS; i++) {
            int x = SECTION_X * 16 + (i & 15);
            int y = SECTION_Y * 16 + (i >> 8);
            int z = SECTION_Z * 16 + (i >> 4 & 15);
            assertEquals(expected.block(x, y, z), actual.block(x, y, z), () -> "at " + x + " " + y + " " + z);
            assertEquals(expected.page(x, y, z).isUniform(), actual.page(x, y, z).isUniform());
        }
        assertEquals(expected.isCollisionFree(), actual.isCollisionFree());
        assertEquals(expected.hasLargeShapes(), actual.hasLargeShapes());
    }

    @Test
    void everyWidthGivesVanillasBlocks() {
        Random random = new Random(26);
        // The most blocks that fit into 4 to 8 bits, of which 5, 6 and 7 leave bits over in each long.
        for (int bits = 4; bits <= PackedBlocks.MAX_BITS; bits++) {
            PalettedContainer<BlockState> states = airSection();
            for (int i = 0; i < BLOCKS; i++) {
                set(states, i, Block.stateById(i < 1 << bits ? i : random.nextInt(1 << bits)));
            }
            assertEquals(bits, states.bitsPerEntry());
            assertSameBlocks(readEachBlock(states), capture(states, PackedBlocksTest::block));
        }
    }

    @Test
    void sectionsWithoutAPaletteAreRefused() {
        PalettedContainer<BlockState> uniform = airSection();
        assertThrows(IllegalArgumentException.class, () -> PackedBlocks.of(uniform, PackedBlocksTest::block));

        PalettedContainer<BlockState> registryIds = airSection();
        for (int i = 0; i < BLOCKS; i++) {
            set(registryIds, i, Block.stateById(i % 1000));
        }
        assertThrows(IllegalArgumentException.class, () -> PackedBlocks.of(registryIds, PackedBlocksTest::block));
    }

    @Test
    void eachKindOfAirKeepsItsId() {
        PalettedContainer<BlockState> states = airSection();
        set(states, 0, Blocks.CAVE_AIR.defaultBlockState());
        set(states, 1, Blocks.VOID_AIR.defaultBlockState());

        TerrainSection section = capture(states, PackedBlocksTest::block);
        assertEquals(Block.getId(Blocks.CAVE_AIR.defaultBlockState()), section.stateId(-16, -32, -48));
        assertEquals(Block.getId(Blocks.VOID_AIR.defaultBlockState()), section.stateId(-15, -32, -48));
        assertEquals(0, section.stateId(-14, -32, -48));
        assertTrue(section.isCollisionFree());
    }

    @Test
    void onlyShapesThatDependOnThePositionAreCapturedAtEach() {
        PalettedContainer<BlockState> states = airSection();
        for (int i = 0; i < BLOCKS; i++) {
            set(states, i, (i % 3 == 0 ? Blocks.BAMBOO : i % 3 == 1 ? Blocks.STONE : Blocks.OAK_FENCE)
                    .defaultBlockState());
        }

        int[] captured = new int[2];
        TerrainSection section = capture(states, (pos, state) -> {
            captured[state.getBlock().hasDynamicShape() ? 1 : 0]++;
            return block(pos, state);
        });
        assertEquals(2, captured[0]);
        assertEquals((BLOCKS + 2) / 3, captured[1]);
        assertSameBlocks(readEachBlock(states), section);
        assertNotEquals(section.block(-16, -32, -48), section.block(-13, -32, -48));
        assertTrue(section.hasLargeShapes());
    }

    /** What is left in the palette of blocks that are gone could be anything, also a mod's block that wants a level. */
    @Test
    void blocksThatAreNoLongerThereAreNotCaptured() {
        PalettedContainer<BlockState> states = airSection();
        set(states, 7, Blocks.BAMBOO.defaultBlockState());
        set(states, 7, Blocks.STONE.defaultBlockState());

        TerrainSection section = capture(states, (pos, state) -> {
            assertNotEquals(Blocks.BAMBOO, state.getBlock());
            return block(pos, state);
        });
        assertSameBlocks(readEachBlock(states), section);
    }

    /** As a damaged save can have it. */
    @Test
    void aBlockThatIsInThePaletteTwiceIsOne() {
        List<BlockState> palette = Collections.nCopies(16, Blocks.STONE.defaultBlockState());
        int[] entries = new int[BLOCKS];
        Arrays.setAll(entries, i -> i % 16);
        PalettedContainer<BlockState> states = PalettedContainer.unpack(strategy, new PackedData<>(palette,
                Optional.of(Arrays.stream(new SimpleBitStorage(4, BLOCKS, entries).getRaw())), 4)).getOrThrow();

        TerrainSection section = capture(states, PackedBlocksTest::block);
        assertTrue(section.page(-16, -32, -48).isUniform());
        assertSame(section.page(-16, -32, -48), section.page(-1, -17, -33));
    }

    @Test
    void laterChangesDoNotReachTheCopy() {
        PalettedContainer<BlockState> states = airSection();
        set(states, 100, Blocks.STONE.defaultBlockState());
        TerrainSection expected = readEachBlock(states);
        TerrainSection section = capture(states, PackedBlocksTest::block);

        for (int i = 0; i < BLOCKS; i++) {
            set(states, i, Blocks.DIRT.defaultBlockState());
        }
        assertSameBlocks(expected, section);
    }

    /** A page's own arrays are only needed where blocks are mixed, and nothing is made for each block. */
    @Test
    void pagesOfOneBlockTakeNoMemoryOfTheirOwn() {
        PalettedContainer<BlockState> states = airSection();
        for (int i = 0; i < BLOCKS / 2; i++) {
            set(states, i, Blocks.STONE.defaultBlockState());
        }

        TerrainSection section = capture(states, PackedBlocksTest::block);
        assertSame(section.page(-16, -32, -48), section.page(-1, -25, -33));
        assertSame(TerrainPage.AIR, section.page(-16, -24, -48));
        long bytes = AllocatedBytes.least(() -> capture(states, PackedBlocksTest::block));
        assertTrue(bytes < BLOCKS, () -> "a section of two blocks took " + bytes + " bytes");
    }
}
