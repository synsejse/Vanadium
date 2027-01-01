package com.synsenetwork.vanadium.light;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * An immutable section of 16×16×16 blocks as light sees them. Any thread may read it and make edited copies. It
 * doesn't know where it is, so that equal ones can be shared.
 *
 * <p>Most blocks look the same to light, so a section usually takes one or two bits per block.
 */
public final class LightSection {
    static final int BLOCKS = SectionPos.SECTION_SIZE * SectionPos.SECTION_SIZE * SectionPos.SECTION_SIZE;

    /** A section of air, such as one above or below the world. */
    public static final LightSection AIR = new LightSection(new char[] {LightMaterials.AIR}, null, 0, false, false);

    /** The different materials in it. */
    private final char[] palette;

    /** Each block's index in the palette, or {@code null} if all blocks are the same. */
    private final long @Nullable [] indices;

    /** The binary logarithm of the bits per index, which are a power of two so that none crosses two longs. */
    private final int bitsShift;

    private final boolean emitting;
    private final boolean dark;

    private LightSection(char[] palette, long @Nullable [] indices, int bitsShift, boolean emitting, boolean dark) {
        this.palette = palette;
        this.indices = indices;
        this.bitsShift = bitsShift;
        this.emitting = emitting;
        this.dark = dark;
    }

    /**
     * Copies a section of a loaded chunk. Server thread; loads nothing. Above and below the world it is air.
     *
     * @param sectionY the section's coordinate, not its index in the chunk
     */
    public static LightSection capture(ServerLevel level, LevelChunk chunk, int sectionY, LightMaterials materials) {
        checkCapture(level, chunk);
        int sectionIndex = chunk.getSectionIndexFromSectionY(sectionY);
        if (sectionIndex < 0 || sectionIndex >= chunk.getSections().length) {
            return AIR;
        }

        // A debug world's blocks are not in its sections.
        boolean debug = level.isDebug();
        LevelChunkSection section = chunk.getSection(sectionIndex);
        if (!debug && section.hasOnlyAir()) {
            return AIR;
        }

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        return fill(materials, (x, y, z) -> debug
                ? chunk.getBlockState(pos.set(chunk.getPos().getBlockX(x), SectionPos.sectionToBlockCoord(sectionY, y),
                        chunk.getPos().getBlockZ(z)))
                : section.getBlockState(x, y, z));
    }

    static void checkCapture(ServerLevel level, LevelChunk chunk) {
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("Light inputs are captured on the server thread, not on "
                    + Thread.currentThread().getName());
        }
        if (chunk.getLevel() != level) {
            throw new IllegalArgumentException("Chunk " + chunk.getPos() + " belongs to another level");
        }
    }

    /** Asks {@code blocks} once for each position, in coordinates of 0 to 15. */
    static LightSection fill(LightMaterials materials, BlockSource blocks) {
        char[] filled = new char[BLOCKS];
        BlockState previous = null;
        int material = LightMaterials.AIR;
        for (int index = 0; index < BLOCKS; index++) {
            BlockState state = blocks.block(index & 15, index >> 8, index >> 4 & 15);
            if (state != previous) {
                previous = state;
                material = materials.of(state);
            }
            filled[index] = (char) material;
        }
        return pack(filled, materials);
    }

    private static LightSection pack(char[] filled, LightMaterials materials) {
        char[] palette = new char[16];
        int paletteSize = 0;
        char[] paletteIndices = new char[BLOCKS];
        int last = 0;
        for (int index = 0; index < BLOCKS; index++) {
            char material = filled[index];
            if (paletteSize == 0 || palette[last] != material) {
                last = 0;
                while (last < paletteSize && palette[last] != material) {
                    last++;
                }
                if (last == paletteSize) {
                    if (paletteSize == palette.length) {
                        palette = Arrays.copyOf(palette, paletteSize * 2);
                    }
                    palette[paletteSize++] = material;
                }
            }
            paletteIndices[index] = (char) last;
        }

        boolean emitting = false;
        boolean dark = true;
        for (int i = 0; i < paletteSize; i++) {
            emitting |= materials.emission(palette[i]) > 0;
            dark &= materials.isDark(palette[i]);
        }
        if (paletteSize == 1) {
            return palette[0] == LightMaterials.AIR
                    ? AIR
                    : new LightSection(new char[] {palette[0]}, null, 0, emitting, dark);
        }

        int bitsShift = 0;
        while (1 << (1 << bitsShift) < paletteSize) {
            bitsShift++;
        }
        long[] indices = new long[BLOCKS << bitsShift >> 6];
        for (int index = 0; index < BLOCKS; index++) {
            int bit = index << bitsShift;
            indices[bit >> 6] |= (long) paletteIndices[index] << (bit & 63);
        }
        return new LightSection(Arrays.copyOf(palette, paletteSize), indices, bitsShift, emitting, dark);
    }

    /**
     * This section with another block, or this very section if light can't tell the blocks apart.
     *
     * @param blockX absolute block coordinate, as the other two; only the position in the section counts
     */
    public LightSection with(int blockX, int blockY, int blockZ, BlockState state, LightMaterials materials) {
        int edited = index(blockX & 15, blockY & 15, blockZ & 15);
        int material = materials.of(state);
        if (this.material(edited) == material) {
            return this;
        }

        char[] filled = new char[BLOCKS];
        for (int index = 0; index < BLOCKS; index++) {
            filled[index] = (char) this.material(index);
        }
        filled[edited] = (char) material;
        return pack(filled, materials);
    }

    /** A block's index from coordinates of 0 to 15, in the order of vanilla's light arrays. */
    static int index(int x, int y, int z) {
        return y << 8 | z << 4 | x;
    }

    int material(int index) {
        if (this.indices == null) {
            return this.palette[0];
        }

        int bit = index << this.bitsShift;
        int mask = (1 << (1 << this.bitsShift)) - 1;
        return this.palette[(int) (this.indices[bit >> 6] >>> (bit & 63)) & mask];
    }

    /** Whether any block in it shines. */
    boolean isEmitting() {
        return this.emitting;
    }

    /** Whether no light gets into any of its blocks and none comes out. */
    boolean isDark() {
        return this.dark;
    }

    /** What a section is filled from. */
    @FunctionalInterface
    interface BlockSource {
        BlockState block(int x, int y, int z);
    }
}
