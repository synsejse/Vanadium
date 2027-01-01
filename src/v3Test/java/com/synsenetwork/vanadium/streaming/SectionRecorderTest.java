package com.synsenetwork.vanadium.streaming;

import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/** What is recorded and encoded later has to be what vanilla writes at once, to the byte. */
final class SectionRecorderTest {
    /** Each needs another kind of palette: a single block, a list, a map and all of the registry. */
    private static final int[] DIFFERENT_BLOCKS = {1, 2, 16, 40, 200, 1000};

    private static final int HEADER = 0x1234;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static PalettedContainer<BlockState> section(int differentBlocks) {
        PalettedContainer<BlockState> section = new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        for (int i = 0; i < 4096; i++) {
            section.set(i & 15, i >> 8, i >> 4 & 15, Block.stateById(i % differentBlocks));
        }
        return section;
    }

    /** As a chunk does, with a few bytes before each section's blocks. */
    private static void write(List<PalettedContainer<BlockState>> sections, FriendlyByteBuf target) {
        for (PalettedContainer<BlockState> section : sections) {
            target.writeShort(HEADER);
            section.write(target);
        }
    }

    private static byte[] writtenByVanilla(List<PalettedContainer<BlockState>> sections) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        write(sections, buffer);
        byte[] written = new byte[buffer.readableBytes()];
        buffer.readBytes(written);
        return written;
    }

    private static RecordedSections record(List<PalettedContainer<BlockState>> sections) {
        SectionRecorder recorder = new SectionRecorder();
        try {
            write(sections, recorder);
            return recorder.finish();
        } finally {
            recorder.release();
        }
    }

    private static List<PalettedContainer<BlockState>> sections() {
        List<PalettedContainer<BlockState>> sections = new ArrayList<>();
        for (int count : DIFFERENT_BLOCKS) {
            sections.add(section(count));
        }
        // Ends with one that has no longs, so that bytes are left behind the last ones.
        sections.add(section(1));
        return sections;
    }

    @Test
    void encodesWhatVanillaWrites() {
        List<PalettedContainer<BlockState>> sections = sections();
        assertArrayEquals(writtenByVanilla(sections), record(sections).encode());
    }

    @Test
    void laterChangesDoNotReachTheRecording() {
        List<PalettedContainer<BlockState>> sections = sections();
        byte[] before = writtenByVanilla(sections);
        RecordedSections recorded = record(sections);

        for (PalettedContainer<BlockState> section : sections) {
            section.set(3, 2, 1, Blocks.DIAMOND_BLOCK.defaultBlockState());
        }
        assertArrayEquals(before, recorded.encode());
    }

    @Test
    void nothingIsEncodedAsNothing() {
        assertArrayEquals(new byte[0], record(List.of()).encode());
    }
}
