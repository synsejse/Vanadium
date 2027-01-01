package com.synsenetwork.vanadium.randomtick;

import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * Lets vanilla write the block states of a section as for a packet, but only copies the long array, which is almost all
 * of it. That asks no block. Used again for each section. Server thread.
 */
final class StatesRecorder extends FriendlyByteBuf {
    /** Enough for the palettes of most sections. In bytes. */
    private static final int INITIAL_CAPACITY = 1024;

    private long[] words = new long[0];

    StatesRecorder() {
        super(Unpooled.buffer(INITIAL_CAPACITY));
    }

    @Override
    public FriendlyByteBuf writeFixedSizeLongArray(long[] values) {
        this.words = values.clone();
        return this;
    }

    PackedSection record(PalettedContainer<BlockState> states) {
        this.clear();
        states.write(this);

        // Vanilla writes the bits, and then one state, a list of states or nothing if the blocks are state ids.
        int bitsPerBlock = this.readByte();
        int[] palette = null;
        if (bitsPerBlock == 0) {
            palette = new int[] {this.readVarInt()};
        } else if (this.isReadable()) {
            palette = this.readVarIntArray();
        }
        return new PackedSection(palette, bitsPerBlock, this.words);
    }
}
