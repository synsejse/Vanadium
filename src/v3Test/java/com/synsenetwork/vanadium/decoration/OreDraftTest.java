package com.synsenetwork.vanadium.decoration;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** On Minecraft's own sections and ores. The block tags aren't bound here, so the ores ask for single blocks. */
final class OreDraftTest {
    private static final int BOTTOM = -32;
    private static final int SECTIONS = 4;
    private static final int TOP = BOTTOM + SECTIONS * 16 - 1;
    private static final int SIZE = 64;

    private static final BlockState AIR;
    private static final BlockState STONE;
    private static final BlockState GRANITE;
    private static final BlockState IRON;
    private static final BlockState NETHERRACK;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        AIR = Blocks.AIR.defaultBlockState();
        STONE = Blocks.STONE.defaultBlockState();
        GRANITE = Blocks.GRANITE.defaultBlockState();
        IRON = Blocks.IRON_ORE.defaultBlockState();
        NETHERRACK = Blocks.NETHERRACK.defaultBlockState();
    }

    /** One that is full of the same block at first. */
    private record Column(int chunkX, int chunkZ, LevelChunkSection[] sections) {
        static Column ofStone(int chunkX, int chunkZ) {
            return of(STONE, chunkX, chunkZ);
        }

        static Column of(BlockState terrain, int chunkX, int chunkZ) {
            LevelChunkSection[] sections = new LevelChunkSection[SECTIONS];
            for (int i = 0; i < SECTIONS; i++) {
                // No test asks for a biome.
                sections[i] = new LevelChunkSection(new PalettedContainer<>(terrain,
                        Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
            }
            return new Column(chunkX, chunkZ, sections);
        }

        OreDraft draft() {
            return this.draft(BOTTOM, TOP);
        }

        OreDraft draft(int lowestY, int highestY) {
            return new OreDraft(this.sections, this.chunkX * 16, this.chunkZ * 16, BOTTOM, lowestY, highestY);
        }

        BlockState get(BlockPos pos) {
            int height = pos.getY() - BOTTOM;
            return this.sections[height >> 4].getBlockState(pos.getX() & 15, height & 15, pos.getZ() & 15);
        }

        void set(BlockPos pos, BlockState state) {
            int height = pos.getY() - BOTTOM;
            this.sections[height >> 4].setBlockState(pos.getX() & 15, height & 15, pos.getZ() & 15, state);
        }

        boolean contains(BlockPos pos) {
            return pos.getX() >> 4 == this.chunkX && pos.getZ() >> 4 == this.chunkZ
                    && pos.getY() >= BOTTOM && pos.getY() <= TOP;
        }

        /** What the layer changes, by position. */
        Map<BlockPos, BlockState> changes(OreLayer layer) {
            Map<BlockPos, BlockState> changes = new HashMap<>();
            layer.forEach((x, y, z, before, after) -> {
                BlockPos pos = new BlockPos(this.chunkX * 16 + x, y, this.chunkZ * 16 + z);
                assertSame(this.get(pos), before);
                changes.put(pos, after);
            });
            assertEquals(layer.size(), changes.size());
            return changes;
        }
    }

    private static OreFeature ore(BlockState target, BlockState ore, float discardChance) {
        return new OreFeature(List.of(new BlockReplacement(new BlockMatchTest(target.getBlock()), ore)), SIZE,
                discardChance);
    }

    private static Map<BlockPos, BlockState> assemble(Column column, OreFeature ore, OreVein... veins) {
        OreDraft draft = column.draft();
        for (OreVein vein : veins) {
            draft.place(ore, vein);
        }
        return column.changes(draft.finish());
    }

    /** Nothing of a vein is lost or doubled at a border, whichever chunk is first. Around x = 0 and z = -16. */
    @Test
    void chunksShareAVeinInAnyOrder() {
        OreFeature ore = ore(STONE, IRON, 0.0F);
        OreVein vein = new OreVein(new BlockPos(-1, 0, -16), SIZE, 7);
        Map<BlockPos, BlockState> expected = new HashMap<>();
        vein.forEachIn(-64, BOTTOM, -64, 64, TOP, 64, (x, y, z) -> expected.put(new BlockPos(x, y, z), IRON));

        List<Column> columns = new ArrayList<>();
        for (int x = -2; x <= 1; x++) {
            for (int z = -3; z <= 1; z++) {
                columns.add(Column.ofStone(x, z));
            }
        }
        for (List<Column> order : List.of(columns, columns.reversed())) {
            Map<BlockPos, BlockState> placed = new HashMap<>();
            int chunks = 0;
            for (Column column : order) {
                Map<BlockPos, BlockState> part = assemble(column, ore, vein);
                chunks += part.isEmpty() ? 0 : 1;
                part.forEach((pos, state) -> {
                    assertTrue(column.contains(pos));
                    placed.put(pos, state);
                });
            }
            assertEquals(expected, placed);
            assertTrue(chunks >= 2, "the vein crosses no border, so this proves nothing");
        }
    }

    /** As granite, which iron may replace, but not the other way round. */
    @Test
    void theOrderOfTheOresSettlesConflicts() {
        OreVein vein = new OreVein(new BlockPos(8, 0, 8), SIZE, 3);
        OreFeature granite = ore(STONE, GRANITE, 0.0F);
        OreFeature iron = new OreFeature(List.of(
                new BlockReplacement(new BlockMatchTest(Blocks.STONE), IRON),
                new BlockReplacement(new BlockMatchTest(Blocks.GRANITE), IRON)), SIZE, 0.0F);

        Column column = Column.ofStone(0, 0);
        OreDraft graniteFirst = column.draft();
        graniteFirst.place(granite, vein);
        graniteFirst.place(iron, vein);
        Map<BlockPos, BlockState> changes = column.changes(graniteFirst.finish());
        assertFalse(changes.isEmpty());
        assertTrue(changes.values().stream().allMatch(state -> state == IRON));

        OreDraft ironFirst = column.draft();
        ironFirst.place(iron, vein);
        ironFirst.place(granite, vein);
        assertEquals(changes, column.changes(ironFirst.finish()));
    }

    /**
     * Two ores that only replace netherrack, as the Nether's, where their veins cross each other and the borders at
     * x = 0 and z = -16. The first one keeps what it has, on every side and whichever chunk is decided first.
     */
    @Test
    void laterOresSettleConflictsTheSameInAllChunks() {
        BlockState gold = Blocks.NETHER_GOLD_ORE.defaultBlockState();
        BlockState quartz = Blocks.NETHER_QUARTZ_ORE.defaultBlockState();
        OreFeature first = ore(NETHERRACK, gold, 0.0F);
        OreFeature second = ore(NETHERRACK, quartz, 0.0F);
        OreVein firstVein = new OreVein(new BlockPos(-1, 0, -16), SIZE, 7);
        OreVein secondVein = new OreVein(new BlockPos(1, 1, -15), SIZE, 8);
        Map<BlockPos, BlockState> expected = new HashMap<>();
        firstVein.forEachIn(-64, BOTTOM, -64, 64, TOP, 64, (x, y, z) -> expected.put(new BlockPos(x, y, z), gold));
        int ofFirst = expected.size();
        int[] conflicts = new int[1];
        secondVein.forEachIn(-64, BOTTOM, -64, 64, TOP, 64, (x, y, z) ->
                conflicts[0] += expected.putIfAbsent(new BlockPos(x, y, z), quartz) == null ? 0 : 1);
        assertTrue(conflicts[0] > 0 && expected.size() > ofFirst, "the veins don't cross, so this proves nothing");

        List<Column> columns = new ArrayList<>();
        for (int x = -2; x <= 1; x++) {
            for (int z = -3; z <= 1; z++) {
                columns.add(Column.of(NETHERRACK, x, z));
            }
        }
        for (List<Column> order : List.of(columns, columns.reversed())) {
            Map<BlockPos, BlockState> placed = new HashMap<>();
            for (Column column : order) {
                OreDraft draft = column.draft();
                draft.startLaterStep();
                draft.place(first, firstVein);
                draft.place(second, secondVein);
                placed.putAll(column.changes(draft.finish()));
            }
            assertEquals(expected, placed);
        }
    }

    /** What features in between have put there stays. A block that both steps want waits for the later one. */
    @Test
    void oresOfTheLaterStepWaitForIt() {
        OreVein early = new OreVein(new BlockPos(-8, 0, -8), SIZE, 13);
        OreVein later = new OreVein(new BlockPos(-6, 2, -7), SIZE, 14);
        OreFeature iron = new OreFeature(List.of(
                new BlockReplacement(new BlockMatchTest(Blocks.STONE), IRON),
                new BlockReplacement(new BlockMatchTest(Blocks.GRANITE), IRON)), SIZE, 0.0F);

        Column column = Column.ofStone(-1, -1);
        Map<BlockPos, BlockState> ofLater = assemble(column, iron, later);
        Map<BlockPos, BlockState> ofEarly = assemble(column, ore(STONE, GRANITE, 0.0F), early);
        assertTrue(ofEarly.keySet().stream().anyMatch(ofLater::containsKey));
        ofEarly.keySet().removeAll(ofLater.keySet());
        assertFalse(ofEarly.isEmpty());

        OreDraft draft = column.draft();
        draft.place(ore(STONE, GRANITE, 0.0F), early);
        draft.startLaterStep();
        draft.place(iron, later);
        OreLayer layer = draft.finish();
        assertTrue(layer.hasLaterOres());
        assertEquals(ofEarly.size() + ofLater.size(), layer.size());

        layer.placeIn(column.sections);
        assertHas(column, ofEarly);

        BlockPos taken = ofLater.keySet().iterator().next();
        BlockState basalt = Blocks.BASALT.defaultBlockState();
        column.set(taken, basalt);
        layer.placeLaterIn(column.sections);
        Map<BlockPos, BlockState> all = new HashMap<>(ofEarly);
        all.putAll(ofLater);
        all.put(taken, basalt);
        assertHas(column, all);
    }

    /** These and stone everywhere else. */
    private static void assertHas(Column column, Map<BlockPos, BlockState> changes) {
        for (BlockPos pos : BlockPos.betweenClosed(-16, BOTTOM, -16, -1, TOP, -1)) {
            assertSame(changes.getOrDefault(pos, STONE), column.get(pos), pos::toShortString);
        }
    }

    @Test
    void withoutALaterStepNothingWaits() {
        OreDraft draft = Column.ofStone(0, 0).draft();
        draft.place(ore(STONE, IRON, 0.0F), new OreVein(new BlockPos(8, 0, 8), SIZE, 3));
        assertFalse(draft.finish().hasLaterOres());
    }

    /** One that is put back to what the terrain has is no change. */
    @Test
    void onlyDifferencesAreKept() {
        OreVein vein = new OreVein(new BlockPos(8, 0, 8), SIZE, 3);
        OreDraft draft = Column.ofStone(0, 0).draft();
        draft.place(ore(STONE, GRANITE, 0.0F), vein);
        draft.place(ore(GRANITE, STONE, 0.0F), vein);
        assertEquals(0, draft.finish().size());
    }

    @Test
    void buriedOresStayAwayFromAir() {
        Column column = Column.ofStone(0, 0);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                column.set(new BlockPos(x, 0, z), AIR);
            }
        }

        OreVein vein = new OreVein(new BlockPos(8, 2, 8), SIZE, 5);
        Map<BlockPos, BlockState> exposed = assemble(column, ore(STONE, IRON, 0.0F), vein);
        Map<BlockPos, BlockState> buried = assemble(column, ore(STONE, IRON, 1.0F), vein);
        assertTrue(exposed.keySet().stream().anyMatch(pos -> Math.abs(pos.getY()) == 1));
        assertFalse(buried.isEmpty());

        exposed.keySet().removeIf(pos -> Math.abs(pos.getY()) == 1);
        assertEquals(exposed, buried);
    }

    /** The chance is the block's own, so blocks that are missing elsewhere don't shift it. */
    @Test
    void eachBlockHasItsOwnChance() {
        OreFeature ore = ore(STONE, IRON, 0.5F);
        OreVein vein = new OreVein(new BlockPos(8, 2, 8), SIZE, 9);
        Column open = openBelow(Column.ofStone(0, 0), 0);
        Map<BlockPos, BlockState> expected = assemble(open, ore, vein);
        assertTrue(expected.keySet().stream().anyMatch(pos -> pos.getY() == 0), "no exposed block got its ore");

        Column halfGone = openBelow(Column.ofStone(0, 0), 0);
        for (int y = BOTTOM; y <= TOP; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 8; x++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (halfGone.get(pos) == STONE) {
                        halfGone.set(pos, Blocks.BEDROCK.defaultBlockState());
                    }
                }
            }
        }
        expected.keySet().removeIf(pos -> pos.getX() < 8);
        assertEquals(expected, assemble(halfGone, ore, vein));
    }

    /** @param y the lowest block that stays */
    private static Column openBelow(Column column, int y) {
        for (BlockPos pos : BlockPos.betweenClosed(0, BOTTOM, 0, 15, y - 1, 15)) {
            column.set(pos, AIR);
        }
        return column;
    }

    /** Above and below the world there is air, as for vanilla's ores. */
    @Test
    void veinsEndAtTheHeightsThatMayChange() {
        Column column = Column.ofStone(-1, -1);
        OreFeature ore = ore(STONE, IRON, 0.0F);
        for (int y : new int[] {BOTTOM, TOP}) {
            Map<BlockPos, BlockState> changes =
                    assemble(column, ore, new OreVein(new BlockPos(-8, y, -8), SIZE, 21));
            assertFalse(changes.isEmpty());
            assertTrue(changes.keySet().stream().allMatch(column::contains));
        }

        OreDraft belowZero = column.draft(BOTTOM, -1);
        belowZero.place(ore, new OreVein(new BlockPos(-8, 0, -8), SIZE, 21));
        Map<BlockPos, BlockState> changes = column.changes(belowZero.finish());
        assertFalse(changes.isEmpty());
        assertTrue(changes.keySet().stream().allMatch(pos -> pos.getY() < 0));
    }

    /** A skipped vein would be missing. Veins that are out of reach only cost time. */
    @Test
    void everyVeinWithABlockInTheChunkReachesIt() {
        Column column = Column.ofStone(-1, 0);
        OreFeature ore = ore(STONE, IRON, 0.0F);
        int reached = 0;
        int missed = 0;
        for (int x = -32; x < 16; x++) {
            for (int z = -16; z < 32; z++) {
                BlockPos origin = new BlockPos(x, TOP + 4, z);
                boolean isReached = column.draft().isReached(origin, SIZE);
                reached += isReached ? 1 : 0;
                missed += isReached ? 0 : 1;
                if (!isReached) {
                    assertTrue(assemble(column, ore, new OreVein(origin, SIZE, 31L * x + z)).isEmpty());
                }
            }
        }
        assertTrue(reached > 0 && missed > 0);
        assertFalse(column.draft().isReached(new BlockPos(-8, TOP + 1 + OreVein.verticalReach(SIZE), 8), SIZE));
        assertTrue(column.draft().isReached(new BlockPos(-8, TOP + OreVein.verticalReach(SIZE), 8), SIZE));
    }

    /** What a neighbour's features have put there stays, and a second time does nothing. */
    @Test
    void placingKeepsWhatHasChangedSince() {
        Column column = Column.ofStone(-1, -1);
        OreDraft draft = column.draft();
        draft.place(ore(STONE, IRON, 0.0F), new OreVein(new BlockPos(-8, 0, -8), SIZE, 13));
        OreLayer layer = draft.finish();
        Map<BlockPos, BlockState> changes = column.changes(layer);
        assertTrue(changes.keySet().stream().anyMatch(pos -> pos.getY() < 0));
        assertTrue(changes.keySet().stream().anyMatch(pos -> pos.getY() >= 0));

        BlockPos taken = changes.keySet().iterator().next();
        BlockState log = Blocks.OAK_LOG.defaultBlockState();
        column.set(taken, log);
        for (int i = 0; i < 2; i++) {
            layer.placeIn(column.sections);
            for (BlockPos pos : BlockPos.betweenClosed(-16, BOTTOM, -16, -1, TOP, -1)) {
                BlockState expected = pos.equals(taken) ? log : changes.getOrDefault(pos, STONE);
                assertSame(expected, column.get(pos));
            }
        }
    }
}
