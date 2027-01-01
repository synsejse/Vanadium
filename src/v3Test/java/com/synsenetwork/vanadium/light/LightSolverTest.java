package com.synsenetwork.vanadium.light;

import com.synsenetwork.vanadium.light.LightWorld.SolvedLight;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Compares the solver's light to that of vanilla's own engines, which light the same world from nothing. */
final class LightSolverTest {
    private static final int MIN = LightWorld.MIN_BLOCK;
    private static final int MAX = LightWorld.MAX_BLOCK;
    private static final int TOP = LightWorld.MIN_Y + LightWorld.HEIGHT - 1;

    private final LightWorld world = new LightWorld();
    private final LightSolver solver = new LightSolver(LightWorld.MATERIALS);
    private final BlockState air = Blocks.AIR.defaultBlockState();
    private final BlockState stone = Blocks.STONE.defaultBlockState();
    private final BlockState lamp = Blocks.GLOWSTONE.defaultBlockState();
    private final BlockState lowerSlab = Blocks.STONE_SLAB.defaultBlockState()
            .setValue(SlabBlock.TYPE, SlabType.BOTTOM);
    private final BlockState upperSlab = this.lowerSlab.setValue(SlabBlock.TYPE, SlabType.TOP);

    /** Sparse worlds have long paths of light, dense ones many pairs of shapes. */
    @Test
    void anyMixOfBlocksIsLitAsInVanilla() {
        for (double density : new double[] {0.002, 0.05, 0.3, 0.7}) {
            LightWorld mixed = mix(density, new Random(7));
            mixed.solveLikeVanilla(this.solver);
        }
    }

    private static LightWorld mix(double density, Random random) {
        LightWorld world = new LightWorld();
        for (int y = LightWorld.MIN_Y; y <= TOP; y++) {
            for (int z = MIN; z <= MAX; z++) {
                for (int x = MIN; x <= MAX; x++) {
                    if (random.nextDouble() < density) {
                        world.set(x, y, z, Block.stateById(random.nextInt(Block.BLOCK_STATE_REGISTRY.size())));
                    }
                }
            }
        }
        return world;
    }

    @Test
    void anOpenWorldIsBrightAndHasNoBlockLight() {
        for (SolvedLight light : this.world.solveLikeVanilla(this.solver).values()) {
            assertEquals(SectionLight.uniform(0), light.block());
            assertEquals(SectionLight.uniform(15), light.sky());
        }
    }

    /** At the corner of four chunks, so that the lamp's light is in eight sections. */
    @Test
    void aRemovedLampLeavesNoLight() {
        this.world.fill(MIN, -20, MIN, MAX, -20, MAX, this.stone);
        Map<SectionPos, SolvedLight> without = this.world.solveLikeVanilla(this.solver);

        Map<SectionPos, SolvedLight> with = this.edit(without, 0, -16, 0, this.lamp);
        assertEquals(15, with.get(SectionPos.of(0, -1, 0)).block().level(0, 0, 0));
        assertEquals(14, with.get(SectionPos.of(-1, -1, 0)).block().level(15, 0, 0));
        assertEquals(12, with.get(SectionPos.of(-1, -2, -1)).block().level(15, 15, 15));

        assertEquals(without, this.edit(with, 0, -16, 0, this.air));
    }

    /** The shaft under the hole reaches down to the bottom through all sections. */
    @Test
    void aHoleInARoofLightsTheShaftBelowItUntilItIsClosed() {
        this.world.fill(MIN, TOP, MIN, MAX, TOP, MAX, this.stone);
        Map<SectionPos, SolvedLight> closed = this.world.solveLikeVanilla(this.solver);
        assertEquals(SectionLight.uniform(0), closed.get(SectionPos.of(-1, -1, 0)).sky());

        Map<SectionPos, SolvedLight> open = this.edit(closed, -1, TOP, 15, this.air);
        assertEquals(15, open.get(SectionPos.of(-1, -2, 0)).sky().level(15, 0, 15));
        assertEquals(14, open.get(SectionPos.of(0, -2, 0)).sky().level(0, 0, 15));

        assertEquals(closed, this.edit(open, -1, TOP, 15, this.stone));
    }

    /** Glass lets the sky through, leaves and water weaken it, and a slab stops it on one side only. */
    @Test
    void roofsThatLetLightThrough() {
        for (Block block : new Block[] {Blocks.GLASS, Blocks.OAK_LEAVES, Blocks.WATER, Blocks.TINTED_GLASS}) {
            this.world.fill(MIN, 0, MIN, MAX, 2, MAX, block.defaultBlockState());
            this.world.solveLikeVanilla(this.solver);
        }
        this.world.fill(MIN, 0, MIN, MAX, 2, MAX, this.air);
        for (BlockState slab : new BlockState[] {this.lowerSlab, this.upperSlab}) {
            this.world.fill(MIN, 0, MIN, MAX, 0, MAX, slab);
            this.world.set(-1, 0, -1, this.air);
            this.world.solveLikeVanilla(this.solver);
        }
    }

    /** Across a chunk border: each slab alone lets light past. */
    @Test
    void twoSlabsTogetherCloseATunnel() {
        this.world.fill(MIN, -20, MIN, MAX, 0, MAX, this.stone);
        this.world.fill(-2, -8, 4, 1, -8, 4, this.air);
        this.world.set(-2, -8, 4, this.lamp);
        this.world.set(-1, -8, 4, this.lowerSlab);
        this.world.set(0, -8, 4, this.lowerSlab);
        Map<SectionPos, SolvedLight> open = this.world.solveLikeVanilla(this.solver);
        assertEquals(14, open.get(SectionPos.of(-1, -1, 0)).block().level(15, 8, 4));
        assertEquals(12, open.get(SectionPos.of(0, -1, 0)).block().level(1, 8, 4));

        Map<SectionPos, SolvedLight> closed = this.edit(open, 0, -8, 4, this.upperSlab);
        assertEquals(14, closed.get(SectionPos.of(-1, -1, 0)).block().level(15, 8, 4));
        assertEquals(SectionLight.uniform(0), closed.get(SectionPos.of(0, -1, 0)).block());
    }

    @Test
    void missingInputsAreAllAskedForAtOnce() {
        Asked asked = new Asked(null, null);

        assertNull(this.solver.solveBlock(asked, -1, 0, 0));
        assertEquals(27, asked.sections.size());
        assertEquals(0, asked.columns.size());
        asked.sections.clear();

        assertNull(this.solver.solveSky(asked, -1, 0, 0));
        assertEquals(27, asked.sections.size());
        assertEquals(9, asked.columns.size());
    }

    /** Whatever surrounds solid stone, and whatever is below an open sky. */
    @Test
    void sectionsWithOnlyOnePossibleLightNeedNoNeighbours() {
        Asked inStone = new Asked(LightSection.fill(LightWorld.MATERIALS, (x, y, z) -> this.stone), null);
        assertEquals(SectionLight.uniform(0), this.solver.solveBlock(inStone, 0, 0, 0));
        assertEquals(SectionLight.uniform(0), this.solver.solveSky(inStone, 0, 0, 0));
        assertEquals(1, inStone.sections.size());

        Asked inSky = new Asked(null, this.world.sky(0, 0));
        assertEquals(SectionLight.uniform(15), this.solver.solveSky(inSky, 0, 0, 0));
        assertEquals(0, inSky.sections.size());
    }

    @Test
    void aDimensionWithoutASkyHasNoSkyLight() {
        Asked asked = new Asked(LightSection.AIR, SkySources.NONE);
        for (int y : new int[] {-128, -1, 0, 126}) {
            assertEquals(SectionLight.uniform(0), this.solver.solveSky(asked, 0, y, 0));
        }
    }

    /**
     * Changes a block and solves again.
     *
     * @return the light after the change, of which only sections that {@link LightChange} names differ from
     * {@code before}
     */
    private Map<SectionPos, SolvedLight> edit(Map<SectionPos, SolvedLight> before, int x, int y, int z,
                                              BlockState state) {
        int sourceBefore = this.world.lowestSourceY(x, z);
        this.world.set(x, y, z, state);
        int sourceAfter = this.world.lowestSourceY(x, z);
        int lowest = Math.max(Math.min(sourceBefore, sourceAfter), LightWorld.MIN_Y - SectionPos.SECTION_SIZE);
        LightChange change = new LightChange(x, z, Math.min(y, lowest),
                Math.max(y, Math.max(sourceBefore, sourceAfter)));
        LongSet affected = new LongOpenHashSet();
        change.addAffected(affected, LightWorld.MIN_SECTION_Y - 1, LightWorld.MAX_SECTION_Y + 1);

        Map<SectionPos, SolvedLight> after = this.world.solveLikeVanilla(this.solver);
        assertNotEquals(before, after);
        for (Map.Entry<SectionPos, SolvedLight> entry : after.entrySet()) {
            if (!affected.contains(entry.getKey().asLong())) {
                assertEquals(before.get(entry.getKey()), entry.getValue(), () -> "Not named: " + entry.getKey());
            }
        }
        return after;
    }

    /** Gives the same inputs everywhere and notes what was asked for. */
    private static final class Asked implements LightView {
        private final @Nullable LightSection section;
        private final @Nullable SkySources sky;
        private final Set<SectionPos> sections = new HashSet<>();
        private final Set<SectionPos> columns = new HashSet<>();

        private Asked(@Nullable LightSection section, @Nullable SkySources sky) {
            this.section = section;
            this.sky = sky;
        }

        @Override
        public @Nullable LightSection section(int sectionX, int sectionY, int sectionZ) {
            this.sections.add(SectionPos.of(sectionX, sectionY, sectionZ));
            return this.section;
        }

        @Override
        public @Nullable SkySources sky(int chunkX, int chunkZ) {
            this.columns.add(SectionPos.of(chunkX, 0, chunkZ));
            return this.sky;
        }
    }
}
