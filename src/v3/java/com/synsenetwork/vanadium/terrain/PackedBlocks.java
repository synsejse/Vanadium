package com.synsenetwork.vanadium.terrain;

import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The blocks of a live section with a palette of its own, read from vanilla's packed entries. A block whose shape is
 * the same everywhere is captured once, and any other at each of its positions. Belongs to one capture on the server
 * thread: the entries are the live ones, so nothing may keep it. It asks for the copies of blocks through a
 * {@link BlockCapture}, so that it can be tested without a level.
 */
final class PackedBlocks implements TerrainSection.PageSource {
    /** The widest entries with a palette. Wider ones are ids of the whole registry. */
    static final int MAX_BITS = 8;

    /** Makes the copy of a block. The position is only valid during the call. */
    @FunctionalInterface
    interface BlockCapture {
        TerrainBlock block(BlockPos pos, BlockState state);
    }

    /**
     * Lets vanilla write a section as for a packet, and only notes its packed entries, without copying them. The
     * palette is read elsewhere.
     */
    private static final class EntriesFinder extends FriendlyByteBuf {
        private long[] words = new long[0];

        private EntriesFinder() {
            super(Unpooled.EMPTY_BUFFER);
        }

        @Override
        public FriendlyByteBuf writeByte(int value) {
            return this;
        }

        @Override
        public FriendlyByteBuf writeVarInt(int value) {
            return this;
        }

        @Override
        public FriendlyByteBuf writeFixedSizeLongArray(long[] values) {
            this.words = values;
            return this;
        }
    }

    private final BlockCapture capture;
    private final List<BlockState> palette;

    /** By their id in the palette, those captured so far whose shape is the same everywhere. */
    private final @Nullable TerrainBlock[] fixed;

    /** From the lowest bits of each long on, by y, z and then x. No entry crosses two of them. */
    private final long[] words;
    private final int bits;
    private final int entriesPerWord;
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    private PackedBlocks(BlockCapture capture, List<BlockState> palette, long[] words, int bits) {
        this.capture = capture;
        this.palette = palette;
        this.fixed = new TerrainBlock[1 << bits];
        this.words = words;
        this.bits = bits;
        this.entriesPerWord = Long.SIZE / bits;
    }

    /** @param states with entries of 1 to {@link #MAX_BITS} bits */
    static PackedBlocks of(PalettedContainer<BlockState> states, BlockCapture capture) {
        int bits = states.bitsPerEntry();
        if (bits < 1 || bits > MAX_BITS) {
            throw new IllegalArgumentException("Entries of " + bits + " bits have no palette to look up");
        }

        EntriesFinder finder = new EntriesFinder();
        states.write(finder);
        List<BlockState> palette = new ArrayList<>();
        states.forEachInPalette(palette::add);
        return new PackedBlocks(capture, palette, finder.words, bits);
    }

    @Override
    public void read(int minX, int minY, int minZ, TerrainBlock[] blocks) {
        int mask = (1 << this.bits) - 1;
        // Goes up by one per block, in the order of TerrainPage.position.
        int position = 0;
        for (int y = minY; y < minY + TerrainPage.SIZE; y++) {
            for (int z = minZ; z < minZ + TerrainPage.SIZE; z++) {
                int entry = (SectionPos.sectionRelative(y) * SectionPos.SECTION_SIZE + SectionPos.sectionRelative(z))
                        * SectionPos.SECTION_SIZE + SectionPos.sectionRelative(minX);
                int word = entry / this.entriesPerWord;
                int inWord = entry - word * this.entriesPerWord;
                long rest = this.words[word] >>> inWord * this.bits;

                for (int x = minX; x < minX + TerrainPage.SIZE; x++) {
                    if (inWord == this.entriesPerWord) {
                        inWord = 0;
                        rest = this.words[++word];
                    }

                    int id = (int) rest & mask;
                    TerrainBlock known = this.fixed[id];
                    blocks[position++] = known == null ? this.captureBlock(id, x, y, z) : known;
                    rest >>>= this.bits;
                    inWord++;
                }
            }
        }
    }

    private TerrainBlock captureBlock(int id, int x, int y, int z) {
        BlockState state = this.palette.get(id);
        TerrainBlock block = this.capture.block(this.pos.set(x, y, z), state);
        if (!state.getBlock().hasDynamicShape()) {
            this.fixed[id] = block;
        }
        return block;
    }
}
