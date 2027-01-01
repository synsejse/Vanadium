package com.synsenetwork.vanadium.generation;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * On Minecraft's own containers and detectors. {@link Section} decides as the mixin does, which is not applied here.
 * That the mixin does it in the generator is for the live suite.
 */
@Timeout(60)
final class TerrainWritesTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final int WIDTH = 16;
    private static final int BLOCKS = WIDTH * WIDTH * WIDTH;

    private static final BlockState AIR;
    private static final BlockState STONE;

    /** More than one palette's worth, so that containers grow during the writes. */
    private static final int STATES = 300;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        AIR = Blocks.AIR.defaultBlockState();
        STONE = Blocks.STONE.defaultBlockState();
    }

    private static final class Section extends PalettedContainer<BlockState> implements TerrainStatesAccess {
        private @Nullable TerrainWrites writes;

        /** How often the detector was locked. */
        private int locks;

        Section() {
            super(AIR, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        }

        @Override
        public @Nullable TerrainWrites vanadium$terrainWrites() {
            return this.writes;
        }

        @Override
        public void vanadium$setTerrainWrites(@Nullable TerrainWrites writes) {
            this.writes = writes;
        }

        @Override
        public void acquire() {
            if (this.writes == null || !this.writes.isCallers()) {
                super.acquire();
                this.locks++;
            }
        }

        @Override
        public void release() {
            if (this.writes == null || !this.writes.isCallers()) {
                super.release();
            }
        }
    }

    private final Section first = new Section();
    private final Section second = new Section();

    private static ThreadingDetector detector(Section section) {
        return Reflection.get(Reflection.field(PalettedContainer.class, "threadingDetector"), section);
    }

    /** Sets every block, some of them twice. */
    private static void fill(PalettedContainer<BlockState> states) {
        for (int i = 0; i < BLOCKS + WIDTH; i++) {
            states.getAndSet(i % WIDTH, i / (WIDTH * WIDTH) % WIDTH, i / WIDTH % WIDTH,
                    Block.BLOCK_STATE_REGISTRY.byId(i * 7 % STATES));
        }
    }

    private static ByteBuf written(PalettedContainer<BlockState> states) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        states.write(buffer);
        return buffer;
    }

    /** With the same palettes in the same order, too, as vanilla's container that is locked for each block. */
    @Test
    void theOwnerLocksOnceAndWritesTheSame() {
        try (TerrainWrites _ = TerrainWrites.begin(this.first, this.second)) {
            fill(this.first);
            fill(this.second);
        }
        assertEquals(1, this.first.locks);
        assertEquals(1, this.second.locks);

        PalettedContainer<BlockState> vanilla =
                new PalettedContainer<>(AIR, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        fill(vanilla);
        assertEquals(written(vanilla), written(this.first));
        assertEquals(written(vanilla), written(this.second));
    }

    /** The same thread gets no pass for a section that it doesn't own, nor for one that it has given back. */
    @Test
    void everyOtherWriteIsChecked() {
        try (TerrainWrites _ = TerrainWrites.begin(this.first)) {
            this.second.getAndSet(0, 0, 0, STONE);
            this.second.getAndSet(1, 0, 0, STONE);
        }
        assertEquals(2, this.second.locks);

        this.first.getAndSet(0, 0, 0, STONE);
        assertEquals(2, this.first.locks);
        Threads.runTogether(1, LIMIT, index -> this.first.getAndSet(1, 0, 0, STONE));
        assertEquals(3, this.first.locks);
    }

    /** As in vanilla: the other write doesn't happen, both threads hear of it, and no other section stays locked. */
    @Test
    void anotherThreadsWriteFailsForBoth() {
        ThreadingDetector detector = detector(this.first);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        // The last one is unlocked first, so the other still waits for that when it fails.
        TerrainWrites writes = TerrainWrites.begin(this.second, this.first);
        Thread other = Thread.ofPlatform().daemon().start(() -> {
            try {
                this.first.getAndSet(0, 0, 0, STONE);
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        Threads.await(() -> Reflection.get(Reflection.field(ThreadingDetector.class, "threadThatFailedToAcquire"),
                detector) == other, "the detector let another thread pass");

        this.first.getAndSet(1, 0, 0, STONE);
        assertThrows(ReportedException.class, writes::close);
        Threads.join(other, LIMIT);
        assertInstanceOf(ReportedException.class, failure.get());
        assertSame(AIR, this.first.get(0, 0, 0));
        assertSame(STONE, this.first.get(1, 0, 0));
        this.second.getAndSet(0, 0, 0, STONE);
        assertEquals(2, this.second.locks);
    }

    /** It would unlock the detector twice. What the failed attempt had locked is free again, and the rest is not. */
    @Test
    void aThreadCannotOwnASectionTwice() {
        try (TerrainWrites writes = TerrainWrites.begin(this.first)) {
            assertThrows(IllegalStateException.class, () -> TerrainWrites.begin(this.second, this.first));
            assertSame(writes, this.first.vanadium$terrainWrites());
            this.first.getAndSet(0, 0, 0, STONE);
            assertEquals(1, this.first.locks);

            this.second.getAndSet(0, 0, 0, STONE);
            assertEquals(2, this.second.locks);
        }
    }

    @Test
    void onlyTheOwnerGivesItBackAndOnlyOnce() {
        TerrainWrites writes = TerrainWrites.begin(this.first);
        Threads.runTogether(1, LIMIT, index -> {
            assertFalse(writes.isCallers());
            assertThrows(IllegalStateException.class, writes::close);
        });
        this.first.getAndSet(0, 0, 0, STONE);
        assertEquals(1, this.first.locks);

        writes.close();
        assertDoesNotThrow(writes::close);
        // A second unlock would let two threads in.
        Semaphore lock = Reflection.get(Reflection.field(ThreadingDetector.class, "lock"), detector(this.first));
        assertEquals(1, lock.availablePermits());
    }

    @Test
    void aFailureGivesTheSectionsBack() {
        assertThrows(IllegalArgumentException.class, () -> {
            try (TerrainWrites _ = TerrainWrites.begin(this.first)) {
                throw new IllegalArgumentException("no surface");
            }
        });
        this.first.getAndSet(0, 0, 0, STONE);
        assertEquals(2, this.first.locks);
    }
}
