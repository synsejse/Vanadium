package com.synsenetwork.vanadium.integration;

import com.mojang.serialization.Codec;
import com.sun.management.ThreadMXBean;
import com.synsenetwork.vanadium.generation.TerrainWrites;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import org.jspecify.annotations.Nullable;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * No container has vanilla's detector, and each still has one owner at a time. A copy stays as it was when its original
 * changes, and is saved and read back the same. All containers are made for this, so the world stays as it is.
 */
final class SectionSnapshotChecks {
    private static final int WIDTH = 16;
    private static final int BLOCKS = WIDTH * WIDTH * WIDTH;

    /** A single block, a list, a map, and ids of the whole registry. */
    private static final int[] DIFFERENT_BLOCKS = {1, 16, 200, 1000};

    /** Ids from here on are not in the sections to begin with, so setting them makes the palettes grow. */
    private static final int FIRST_NEW_ID = 2000;

    /** How many copies one thread packs while another goes on changing the original. */
    private static final int HANDED_COPIES = 100;

    /** How often two threads ask for the same copy together. */
    private static final int RACES = 20;

    /** Those of a chunk in the Overworld, for the measurement. */
    private static final int CHUNK_SECTIONS = 24;

    /** The smallest of them counts, because the first ones also load classes. */
    private static final int MEASUREMENTS = 32;

    private static final Duration THREAD_LIMIT = Duration.ofSeconds(30);

    private static final Field DETECTOR = Reflection.field(PalettedContainer.class, "threadingDetector");
    private static final Field OWNER = Reflection.field(PalettedContainer.class, "vanadium$owner");

    /** A copy on its way to the thread that packs it, and the blocks that the original had. */
    private record Handed(PalettedContainer<BlockState> copy, List<BlockState> blocks) {
    }

    private final ServerLevel level;
    private final PalettedContainerFactory factory;

    /** Keeps what is measured from being optimized away. */
    private @Nullable Object made;

    SectionSnapshotChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.factory = this.level.palettedContainerFactory();
    }

    void schedule(TickedChecks checks) {
        checks.then("section snapshots: every use locks without a detector", this::checkLocks);
        checks.then("section snapshots: only the owner unlocks a copy", this::checkOtherThreads);
        checks.then("section snapshots: one of two threads gets a copy", this::checkCompetingThreads);
        checks.then("section snapshots: the owner of a chunk passes", this::checkTerrainOwner);
        checks.then("section snapshots: originals and copies change on their own", this::checkIsolation);
        checks.then("section snapshots: pack copies while the original changes", this::checkHandedCopies);
        checks.then("section snapshots: copy and lock without the detector's memory", this::checkAllocation);
    }

    private static boolean isLocked(PalettedContainer<?> container) {
        return Reflection.get(OWNER, container) != null;
    }

    private static BlockState state(int id) {
        return Block.BLOCK_STATE_REGISTRY.byIdOrThrow(id);
    }

    private PalettedContainer<BlockState> section(int differentBlocks) {
        PalettedContainer<BlockState> section = this.factory.createForBlockStates();
        for (int i = 0; i < BLOCKS; i++) {
            set(section, i, state(i % differentBlocks));
        }
        return section;
    }

    private static void set(PalettedContainer<BlockState> section, int index, BlockState state) {
        section.set(index % WIDTH, index / (WIDTH * WIDTH), index / WIDTH % WIDTH, state);
    }

    private static List<BlockState> blocks(PalettedContainer<BlockState> section) {
        List<BlockState> blocks = new ArrayList<>(BLOCKS);
        for (int i = 0; i < BLOCKS; i++) {
            blocks.add(section.get(i % WIDTH, i / (WIDTH * WIDTH), i / WIDTH % WIDTH));
        }
        return blocks;
    }

    private void checkLocks() {
        LevelChunkSection section = new LevelChunkSection(this.factory);
        checkWithoutDetector(section);
        checkWithoutDetector(section.copy());
        PalettedContainer<BlockState> unpacked = PalettedContainer.unpack(this.factory.blockStatesStrategy(),
                section.getStates().pack(this.factory.blockStatesStrategy())).getOrThrow();
        check(Reflection.get(DETECTOR, unpacked) == null, "a container that was read has a detector");

        this.forEachUse((name, use) -> {
            PalettedContainer<BlockState> copy = this.section(16).copy();
            use.accept(copy);
            check(!isLocked(copy), () -> name + " leaves a copy locked");

            copy.acquire();
            check(isLocked(copy), "a copy is not locked");
            check(!isLocked(copy.copy()), "the copy of a locked copy is locked");
            // Vanilla would wait for itself here.
            checkFails(IllegalStateException.class, () -> use.accept(copy), name + " ignores the lock");
            check(isLocked(copy), () -> name + " has unlocked what it did not lock");
            copy.release();
            check(!isLocked(copy), "a copy stays locked");
        });
    }

    private static void checkWithoutDetector(LevelChunkSection section) {
        check(Reflection.get(DETECTOR, section.getStates()) == null
                && Reflection.get(DETECTOR, section.getBiomes()) == null, "a section has a detector");
    }

    /** Everything that locks. */
    private void forEachUse(BiConsumer<String, Consumer<PalettedContainer<BlockState>>> body) {
        body.accept("set", copy -> copy.set(1, 2, 3, state(1)));
        body.accept("getAndSet", copy -> copy.getAndSet(1, 2, 3, state(1)));
        body.accept("write", copy -> copy.write(new FriendlyByteBuf(Unpooled.buffer())));
        body.accept("pack", copy -> copy.pack(this.factory.blockStatesStrategy()));
        body.accept("read", copy -> {
            FriendlyByteBuf written = new FriendlyByteBuf(Unpooled.buffer());
            this.section(16).write(written);
            copy.read(written);
        });
    }

    /** Returns what the action failed with. */
    private static RuntimeException checkFails(Class<? extends RuntimeException> type, Runnable action,
            String message) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            check(type.isInstance(failure), () -> message + ": " + failure);
            return failure;
        }
        throw new AssertionError(message);
    }

    /** A release by another thread changes nothing, also once the owner has left and come back. */
    private void checkOtherThreads() {
        PalettedContainer<BlockState> copy = this.section(16).copy();
        for (int turn = 0; turn < 2; turn++) {
            copy.acquire();
            Threads.runTogether(1, THREAD_LIMIT, index -> checkFails(IllegalStateException.class, copy::release,
                    "another thread has unlocked a copy"));
            check(Reflection.get(OWNER, copy) == Thread.currentThread(),
                    "a copy has another owner after another thread's release");

            copy.release();
            check(!isLocked(copy), "a copy stays locked after another thread's release");
        }
        this.forEachUse((name, use) -> use.accept(copy));
    }

    /** What the calling thread was refused with names it and the owner, and has the owner's stack. */
    private static void checkCollision(RuntimeException collision, Thread owner) {
        String message = collision.getMessage();
        check(message.contains(owner.getName()) && message.contains(Thread.currentThread().getName()),
                () -> "a collision does not name both threads: " + message);
        check(collision.getCause() != null && collision.getCause().getStackTrace().length > 0,
                "a collision does not have the owner's stack");
    }

    /** Whoever comes second fails at once, while the owner is still inside, and the owner goes on. */
    private void checkCompetingThreads() {
        PalettedContainer<BlockState> copy = this.section(16).copy();
        List<BlockState> blocks = blocks(copy);
        Thread holder = Thread.currentThread();
        copy.acquire();
        this.forEachUse((name, use) -> {
            Threads.runTogether(1, THREAD_LIMIT, index -> checkCollision(checkFails(IllegalStateException.class,
                    () -> use.accept(copy), name + " ignores another thread's lock"), holder));
            check(Reflection.get(OWNER, copy) == holder, () -> name + " has taken the copy from its owner");
        });
        copy.release();
        check(blocks(copy).equals(blocks), "a refused thread has changed a copy");

        CyclicBarrier together = new CyclicBarrier(2);
        Threads.runTogether(2, THREAD_LIMIT, index -> {
            for (int race = 0; race < RACES; race++) {
                Threads.await(together);
                IllegalStateException collision = null;
                try {
                    copy.acquire();
                } catch (IllegalStateException refused) {
                    collision = refused;
                }
                Threads.await(together);

                // Nobody leaves before both have looked.
                Thread owner = Reflection.get(OWNER, copy);
                if (collision == null) {
                    check(owner == Thread.currentThread(), "both threads got in");
                } else {
                    check(owner != null && owner != Thread.currentThread(), "no other thread got in");
                    checkCollision(collision, owner);
                }
                Threads.await(together);

                if (collision == null) {
                    copy.release();
                }
            }
        });
        check(!isLocked(copy), "a copy stays locked after the races");
        this.forEachUse((name, use) -> use.accept(copy));
    }

    /** It locks once and passes from then on. Its copies are not its own, and another thread gets no pass. */
    private void checkTerrainOwner() {
        ProtoChunk chunk = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, this.level, this.factory, null);
        PalettedContainer<BlockState> states = chunk.getSection(0).getStates();
        try (TerrainWrites _ = TerrainWrites.begin(chunk)) {
            this.forEachUse((name, use) -> {
                use.accept(states);
                check(isLocked(states), () -> name + " has unlocked the owner's section");
            });
            check(!isLocked(states.copy()), "the copy of an owned section is locked");
            Threads.runTogether(1, THREAD_LIMIT, index -> checkFails(IllegalStateException.class, states::release,
                    "another thread passes as the owner when it unlocks"));
            Thread holder = Thread.currentThread();
            Threads.runTogether(1, THREAD_LIMIT, index -> checkCollision(checkFails(IllegalStateException.class,
                    states::acquire, "another thread passes as the owner when it locks"), holder));
            check(isLocked(states), "another thread has unlocked the owner's section");
        }
        check(!isLocked(states), "a section stays locked after its owner is done");
    }

    private void checkIsolation() {
        for (int different : DIFFERENT_BLOCKS) {
            PalettedContainer<BlockState> original = this.section(different);
            List<BlockState> blocks = blocks(original);
            PalettedContainer<BlockState> changed = original.copy();
            PalettedContainer<BlockState> kept = changed.copy();

            // Each gets blocks of its own, enough for a wider palette.
            for (int i = 0; i < BLOCKS; i += 3) {
                set(original, i, state(FIRST_NEW_ID + i % 300));
                changed.getAndSetUnchecked(i % WIDTH, i / (WIDTH * WIDTH), i / WIDTH % WIDTH,
                        state(FIRST_NEW_ID + 300 + i % 300));
            }

            check(blocks(kept).equals(blocks), () -> "a copy of " + different + " blocks has changed");
            for (int i = 0; i < BLOCKS; i++) {
                boolean isSet = i % 3 == 0;
                BlockState inOriginal = isSet ? state(FIRST_NEW_ID + i % 300) : blocks.get(i);
                BlockState inCopy = isSet ? state(FIRST_NEW_ID + 300 + i % 300) : blocks.get(i);
                check(original.get(i % WIDTH, i / (WIDTH * WIDTH), i / WIDTH % WIDTH) == inOriginal,
                        () -> "the original of " + different + " blocks is not what was set");
                check(changed.get(i % WIDTH, i / (WIDTH * WIDTH), i / WIDTH % WIDTH) == inCopy,
                        () -> "a changed copy of " + different + " blocks is not what was set");
            }

            Codec<PalettedContainer<BlockState>> codec = this.factory.blockStatesContainerCodec();
            Tag saved = codec.encodeStart(NbtOps.INSTANCE, kept).getOrThrow();
            check(blocks(codec.parse(NbtOps.INSTANCE, saved).getOrThrow()).equals(blocks),
                    () -> "a copy of " + different + " blocks is read back differently");
        }
    }

    /** As a save does it: one thread copies and goes on, and another locks the copy to pack it. */
    private void checkHandedCopies() {
        PalettedContainer<BlockState> original = this.section(16);
        BlockingQueue<Handed> queue = new LinkedBlockingQueue<>();
        Threads.runTogether(2, THREAD_LIMIT, index -> {
            for (int i = 0; i < HANDED_COPIES; i++) {
                if (index == 0) {
                    queue.add(new Handed(original.copy(), blocks(original)));
                    for (int block = i; block < BLOCKS; block += HANDED_COPIES) {
                        set(original, block, state(FIRST_NEW_ID + i));
                    }
                } else {
                    Handed handed = Objects.requireNonNull(
                            queue.poll(THREAD_LIMIT.toSeconds(), TimeUnit.SECONDS), "no copy was handed over");
                    PalettedContainer<BlockState> loaded = PalettedContainer.unpack(
                            this.factory.blockStatesStrategy(),
                            handed.copy().pack(this.factory.blockStatesStrategy())).getOrThrow();
                    check(blocks(loaded).equals(handed.blocks()), "a copy was packed with later blocks");
                }
            }
        });
    }

    /** The detector's memory must not come back with the first lock either. */
    private void checkAllocation() {
        long detector = allocatedBytes(() -> this.made = new ThreadingDetector("PalettedContainer"));
        check(detector > 0, "the JVM does not count allocated bytes");

        for (int different : DIFFERENT_BLOCKS) {
            PalettedContainer<BlockState> original = this.section(different);
            long copied = allocatedBytes(() -> this.made = original.copy());
            long locked = allocatedBytes(() -> {
                PalettedContainer<BlockState> copy = original.copy();
                copy.acquire();
                copy.release();
                this.made = copy;
            });
            System.out.println("SECTION_SNAPSHOT blocks=" + different + " bytes=" + copied + " detectorBytes="
                    + detector);
            check(locked == copied, () -> "a copy takes " + copied + " bytes, and " + locked + " once it was locked");
        }

        LevelChunkSection section = new LevelChunkSection(this.factory);
        LevelChunkSection[] sections = new LevelChunkSection[CHUNK_SECTIONS];
        long chunk = allocatedBytes(() -> {
            for (int i = 0; i < CHUNK_SECTIONS; i++) {
                sections[i] = section.copy();
            }
        });
        System.out.println("SECTION_SNAPSHOT emptySections=" + CHUNK_SECTIONS + " bytes=" + chunk
                + " detectorBytes=" + 2 * CHUNK_SECTIONS * detector);
        this.made = null;
    }

    private static long allocatedBytes(Runnable action) {
        ThreadMXBean threads = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        long least = Long.MAX_VALUE;
        for (int i = 0; i < MEASUREMENTS; i++) {
            long before = threads.getCurrentThreadAllocatedBytes();
            action.run();
            least = Math.min(least, threads.getCurrentThreadAllocatedBytes() - before);
        }
        return least;
    }
}
