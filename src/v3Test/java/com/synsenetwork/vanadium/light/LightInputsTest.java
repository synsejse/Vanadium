package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.phys.shapes.Shapes;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LightInputsTest {
    private static final LightMaterials MATERIALS = LightWorld.MATERIALS;

    @Test
    void everyStateKeepsItsEmissionAndDampening() {
        assertEquals(LightMaterials.AIR, MATERIALS.of(Blocks.AIR.defaultBlockState()));
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            int material = MATERIALS.of(state);
            assertEquals(state.getLightEmission(), MATERIALS.emission(material), state::toString);
            assertEquals(Math.max(1, state.getLightDampening()), MATERIALS.loss(material), state::toString);
        }
    }

    @Test
    void facesCloseTogetherAsInVanilla() {
        Random random = new Random(1);
        int states = Block.BLOCK_STATE_REGISTRY.size();
        for (int i = 0; i < 200_000; i++) {
            BlockState from = Block.stateById(random.nextInt(states));
            BlockState to = Block.stateById(random.nextInt(states));
            Direction direction = Direction.values()[random.nextInt(6)];
            boolean expected = Shapes.faceShapeOccludes(LightEngine.getOcclusionShape(from, direction),
                    LightEngine.getOcclusionShape(to, direction.getOpposite()));
            assertEquals(expected, MATERIALS.occludes(MATERIALS.of(from), MATERIALS.of(to), direction.ordinal()),
                    () -> from + " " + direction + " " + to);
        }
    }

    /** With one material up to more than 16, so that an index takes each number of bits up to eight. */
    @Test
    void aSectionGivesBackItsBlocks() {
        int states = Block.BLOCK_STATE_REGISTRY.size();
        for (int different : new int[] {1, 2, 4, 16, 4096}) {
            Random random = new Random(different);
            BlockState[] choice = new BlockState[different];
            for (int i = 0; i < different; i++) {
                choice[i] = Block.stateById(random.nextInt(states));
            }
            BlockState[] blocks = new BlockState[LightSection.BLOCKS];
            for (int i = 0; i < blocks.length; i++) {
                blocks[i] = choice[random.nextInt(different)];
            }

            LightSection section = LightSection.fill(MATERIALS, (x, y, z) -> blocks[LightSection.index(x, y, z)]);
            for (int i = 0; i < blocks.length; i++) {
                assertEquals(MATERIALS.of(blocks[i]), section.material(i));
            }
        }
    }

    @Test
    void anEditThatLightCannotSeeChangesNothing() {
        LightSection stone = LightSection.fill(MATERIALS, (x, y, z) -> Blocks.STONE.defaultBlockState());
        assertTrue(stone.isDark());
        assertSame(stone, stone.with(-1, -1, -1, Blocks.DIRT.defaultBlockState(), MATERIALS));

        LightSection lit = stone.with(-1, -16, 17, Blocks.GLOWSTONE.defaultBlockState(), MATERIALS);
        assertTrue(lit.isEmitting());
        assertFalse(lit.isDark());
        assertFalse(stone.isEmitting());
        assertEquals(MATERIALS.of(Blocks.GLOWSTONE.defaultBlockState()),
                lit.material(LightSection.index(15, 0, 1)));
        assertSame(LightSection.AIR, LightSection.AIR.with(0, 0, 0, Blocks.STONE.defaultBlockState(), MATERIALS)
                .with(0, 0, 0, Blocks.AIR.defaultBlockState(), MATERIALS));
    }

    @Test
    void aChangeReachesFourteenSteps() {
        LongSet sections = new LongOpenHashSet();
        new LightChange(-1, 8, -2, -2).addAffected(sections, -1, 20);

        assertTrue(sections.contains(SectionPos.asLong(0, -1, 0)));
        assertTrue(sections.contains(SectionPos.asLong(0, 0, -1)));
        assertFalse(sections.contains(SectionPos.asLong(-2, 0, 0)), "16 steps along x and 2 along y");
        assertFalse(sections.contains(SectionPos.asLong(-1, -2, 0)), "Below the lowest section");

        sections.clear();
        new LightChange(8, 8, Short.MIN_VALUE, 40).addAffected(sections, -5, 20);
        assertTrue(sections.contains(SectionPos.asLong(0, -5, 0)));
        assertTrue(sections.contains(SectionPos.asLong(0, 3, 0)));
        assertFalse(sections.contains(SectionPos.asLong(0, 4, 0)));
    }
}
