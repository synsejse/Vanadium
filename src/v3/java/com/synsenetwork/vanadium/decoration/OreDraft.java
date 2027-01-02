package com.synsenetwork.vanadium.decoration;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * The ores of one chunk while they are decided, on top of terrain that nobody changes meanwhile. An ore may replace
 * what an earlier one left. Only air of the terrain itself counts as open, and never air of another chunk, which could
 * have its features already. Belongs to one thread.
 */
final class OreDraft {
    private static final int CHUNK_BLOCKS = 16;
    private static final int SECTION_BLOCKS = 16;

    /** Sorts the cells of the later step behind all others. A cell itself is far smaller. */
    private static final int LATER = 1 << 30;

    private static final BlockState ABOVE_AND_BELOW = Blocks.AIR.defaultBlockState();
    private static final BlockState OTHER_CHUNK = Blocks.BEDROCK.defaultBlockState();

    private final LevelChunkSection[] sections;
    private final int minX;
    private final int minZ;
    private final int bottomY;

    /** The blocks that may change, both ends included. */
    private final int lowestY;
    private final int highestY;

    /** By {@link OreLayer#cell}. */
    private final Int2ObjectMap<BlockState> changes = new Int2ObjectOpenHashMap<>();

    /** Those of the changes that an ore of the later step has made, maybe on top of an earlier one. */
    private @Nullable IntSet laterCells;

    private final SingleThreadedRandomSource blockRandom = new SingleThreadedRandomSource(0);
    private final BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();
    private final Function<BlockPos, BlockState> terrain = this::terrainAt;

    /** For a test that has no chunk. */
    OreDraft(LevelChunkSection[] sections, int minX, int minZ, int bottomY, int lowestY, int highestY) {
        this.sections = sections;
        this.minX = minX;
        this.minZ = minZ;
        this.bottomY = bottomY;
        this.lowestY = lowestY;
        this.highestY = highestY;
    }

    static OreDraft of(ChunkAccess chunk) {
        // Of an old chunk only the part below zero is new.
        LevelHeightAccessor changing = chunk.getHeightAccessorForGeneration();
        int filledEndY = chunk.getMinY() + (chunk.getHighestFilledSectionIndex() + 1) * SECTION_BLOCKS;
        return new OreDraft(chunk.getSections(), chunk.getPos().getMinBlockX(), chunk.getPos().getMinBlockZ(),
                chunk.getMinY(), changing.getMinY(), Math.min(changing.getMaxY(), filledEndY - 1));
    }

    /** False if no vein of this size from there has a block that may change. */
    boolean isReached(BlockPos origin, int size) {
        int reach = OreVein.reach(size);
        int verticalReach = OreVein.verticalReach(size);
        return origin.getX() + reach >= this.minX && origin.getX() - reach < this.minX + CHUNK_BLOCKS
                && origin.getZ() + reach >= this.minZ && origin.getZ() - reach < this.minZ + CHUNK_BLOCKS
                && origin.getY() + verticalReach >= this.lowestY && origin.getY() - verticalReach <= this.highestY;
    }

    /** All ores from here on have the later step. */
    void startLaterStep() {
        if (this.laterCells == null) {
            this.laterCells = new IntOpenHashSet();
        }
    }

    void place(OreFeature ore, OreVein vein) {
        vein.forEachIn(this.minX, this.lowestY, this.minZ,
                this.minX + CHUNK_BLOCKS - 1, this.highestY, this.minZ + CHUNK_BLOCKS - 1,
                (x, y, z) -> this.replace(ore, vein, x, y, z));
    }

    private void replace(OreFeature ore, OreVein vein, int x, int y, int z) {
        this.blockPos.set(x, y, z);
        int cell = OreLayer.cell(x - this.minX, y - this.bottomY, z - this.minZ);
        BlockState changed = this.changes.get(cell);
        BlockState current = changed == null ? this.terrainAt(this.blockPos) : changed;

        this.blockRandom.setSeed(vein.blockSeed(x, y, z));
        for (BlockReplacement target : ore.targetStates()) {
            if (ore.canPlaceOre(current, this.terrain, this.blockRandom, target, this.blockPos)) {
                this.changes.put(cell, target.state());
                if (this.laterCells != null) {
                    this.laterCells.add(cell);
                }
                return;
            }
        }
    }

    private BlockState terrainAt(BlockPos pos) {
        int height = pos.getY() - this.bottomY;
        if (height < 0 || height >= this.sections.length * SECTION_BLOCKS) {
            return ABOVE_AND_BELOW;
        }

        int localX = pos.getX() - this.minX;
        int localZ = pos.getZ() - this.minZ;
        if (localX < 0 || localX >= CHUNK_BLOCKS || localZ < 0 || localZ >= CHUNK_BLOCKS) {
            return OTHER_CHUNK;
        }
        return this.sections[SectionPos.blockToSectionCoord(height)]
                .getBlockState(localX, SectionPos.sectionRelative(height), localZ);
    }

    OreLayer finish() {
        int[] cells = this.changes.keySet().toIntArray();
        if (this.laterCells != null) {
            for (int i = 0; i < cells.length; i++) {
                cells[i] |= this.laterCells.contains(cells[i]) ? LATER : 0;
            }
        }
        Arrays.sort(cells);

        List<OreLayer.Replacement> replacements = new ArrayList<>();
        Object2IntMap<OreLayer.Replacement> indexes = new Object2IntOpenHashMap<>();
        indexes.defaultReturnValue(-1);
        long[] layer = new long[cells.length];
        int size = 0;
        int laterStart = 0;
        for (int sorted : cells) {
            int cell = sorted & ~LATER;
            BlockState before = this.sections[cell >> 12].getBlockState(cell & 15, cell >> 8 & 15, cell >> 4 & 15);
            BlockState after = this.changes.get(cell);
            if (before == after) {
                continue;
            }

            OreLayer.Replacement replacement = new OreLayer.Replacement(before, after);
            int index = indexes.getInt(replacement);
            if (index < 0) {
                index = replacements.size();
                replacements.add(replacement);
                indexes.put(replacement, index);
            }
            layer[size++] = OreLayer.change(cell, index);
            laterStart += sorted == cell ? 1 : 0;
        }
        return new OreLayer(this.bottomY, Arrays.copyOf(layer, size), laterStart, replacements);
    }
}
