package com.synsenetwork.vanadium.integration;

import com.sun.management.ThreadMXBean;
import com.synsenetwork.vanadium.generation.TerrainWrites;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import org.jspecify.annotations.Nullable;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A copy of a section has the palette and the packed blocks of the original until one of them writes, and neither ever
 * sees what the other wrote. Nobody writes to a container while another thread copies it. One check holds a thread
 * while it reads the copy of a loaded section, and the server changes the section. The others use containers made for
 * this.
 */
final class SharedWordsChecks {
    private static final ChunkPos CHUNK = new ChunkPos(-410, 430);
    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);
    private static final int TICKET_RADIUS = 1;
    private static final Duration LOADING_LIMIT = Duration.ofSeconds(120);

    /** The lowest block of the section that is changed while it is read. */
    private static final int SECTION_Y = 208;

    private static final int WIDTH = 16;
    private static final int BLOCKS = WIDTH * WIDTH * WIDTH;

    /** The first and the last blocks of a row that have no neighbours in other chunks, which may still be loading. */
    private static final int NEAR = 1;
    private static final int FAR = WIDTH - 2;

    /** A list with room for more, a full one, a map with room, and ids of the whole registry. */
    private static final int[] DIFFERENT_BLOCKS = {10, 16, 200, 1000};

    /** As above, and a single block, whose palette vanilla does not copy. */
    private static final int[] READ_BLOCKS = {1, 10, 16, 200, 1000};

    /** Ids from here on are not in the sections to begin with. */
    private static final int FIRST_NEW_ID = 2000;

    private static final int RACES = 20;

    /** The smallest of them counts, because the first ones also load classes. */
    private static final int MEASUREMENTS = 32;

    private static final Duration THREAD_LIMIT = Duration.ofSeconds(30);

    private static final Field DATA = Reflection.field(PalettedContainer.class, "data");
    private static final Field OWNER = Reflection.field(PalettedContainer.class, "vanadium$owner");

    /** Writes half of the packed blocks, and the rest after somebody has changed the original. */
    private static final class HalfWritten extends FriendlyByteBuf {
        private final CountDownLatch halfDone = new CountDownLatch(1);
        private final CountDownLatch changed = new CountDownLatch(1);

        HalfWritten() {
            super(Unpooled.buffer());
        }

        @Override
        public FriendlyByteBuf writeFixedSizeLongArray(long[] words) {
            for (int i = 0; i < words.length; i++) {
                if (i == words.length / 2) {
                    this.halfDone.countDown();
                    Threads.await(this.changed, "the section was not changed");
                }
                this.writeLong(words[i]);
            }
            return this;
        }
    }

    private final ServerLevel level;
    private final PalettedContainerFactory factory;

    /** Keeps what is measured from being optimized away. */
    private @Nullable Object made;

    SharedWordsChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.factory = this.level.palettedContainerFactory();
    }

    void schedule(TickedChecks checks) {
        checks.then("shared words: every write leaves the copies alone", this::checkWrites);
        checks.then("shared words: a packet leaves the copies alone", this::checkReads);
        checks.then("shared words: the owner of a chunk writes after a copy", this::checkTerrainOwner);
        checks.then("shared words: originals and copies write together", this::checkTogether);
        checks.then("shared words: nobody writes during a copy", this::checkWritersDuringCopy);
        checks.then("shared words: nobody copies what another thread has", this::checkCopyDuringWrite);
        checks.then("shared words: a failed copy leaves the section as it was", this::checkFailedCopy);
        checks.then("shared words: only the first write copies", this::checkAllocation);

        checks.then("shared words: ask for a chunk", () ->
                this.level.getChunkSource().addTicketWithRadius(TICKET, CHUNK, TICKET_RADIUS));
        checks.await("shared words: the chunk is there", LOADING_LIMIT, () ->
                this.level.getChunkSource().getChunkNow(CHUNK.x(), CHUNK.z()) != null);
        checks.then("shared words: change a loaded section while its copy is read", this::checkLoadedSection);
        checks.then("shared words: remove the ticket", () ->
                this.level.getChunkSource().removeTicketWithRadius(TICKET, CHUNK, TICKET_RADIUS));
    }

    /** Vanilla's record of the palette and the packed blocks. Who reads a block without a lock sees one of these. */
    private static PalettedContainer.Data<?> data(PalettedContainer<?> container) {
        return Reflection.get(DATA, container);
    }

    private static long[] words(PalettedContainer<?> container) {
        return data(container).storage().getRaw();
    }

    private static BlockState state(int id) {
        return Block.BLOCK_STATE_REGISTRY.byIdOrThrow(id);
    }

    private static void fill(PalettedContainer<BlockState> section, int firstId, int differentBlocks) {
        for (int i = 0; i < BLOCKS; i++) {
            section.set(i % WIDTH, i / (WIDTH * WIDTH), i / WIDTH % WIDTH, state(firstId + i % differentBlocks));
        }
    }

    private PalettedContainer<BlockState> section(int firstId, int differentBlocks) {
        PalettedContainer<BlockState> section = this.factory.createForBlockStates();
        fill(section, firstId, differentBlocks);
        return section;
    }

    private static List<BlockState> blocks(PalettedContainer<BlockState> section) {
        List<BlockState> blocks = new ArrayList<>(BLOCKS);
        for (int i = 0; i < BLOCKS; i++) {
            blocks.add(section.get(i % WIDTH, i / (WIDTH * WIDTH), i / WIDTH % WIDTH));
        }
        return blocks;
    }

    /** Also the values that are in no block any more. Empty for ids of the whole registry, which have no palette. */
    private static List<BlockState> palette(PalettedContainer<BlockState> section) {
        List<BlockState> palette = new ArrayList<>();
        if (!(data(section).palette() instanceof GlobalPalette<?>)) {
            section.forEachInPalette(palette::add);
        }
        return palette;
    }

    /** Everything that writes. Each changes the block at the origin, which is the state with id 0. */
    private void forEachWrite(int differentBlocks, BiConsumer<String, Consumer<PalettedContainer<BlockState>>> body) {
        body.accept("set", section -> section.set(0, 0, 0, state(1)));
        body.accept("getAndSet", section -> section.getAndSet(0, 0, 0, state(1)));
        body.accept("getAndSetUnchecked", section -> section.getAndSetUnchecked(0, 0, 0, state(1)));
        body.accept("set of a new block", section -> section.set(0, 0, 0, state(FIRST_NEW_ID)));
        // Of the same width, for which vanilla reads into the array that is there.
        body.accept("read", section -> {
            FriendlyByteBuf written = new FriendlyByteBuf(Unpooled.buffer());
            try {
                this.section(FIRST_NEW_ID, differentBlocks).write(written);
                section.read(written);
            } finally {
                written.release();
            }
        });
    }

    /**
     * The values in the palettes count too: a new one in the palette of a copy would do no harm until the copy gets
     * another one with the same id.
     */
    private void checkWrites() {
        for (int different : DIFFERENT_BLOCKS) {
            this.forEachWrite(different, (name, write) -> {
                PalettedContainer<BlockState> original = this.section(0, different);
                List<BlockState> before = blocks(original);
                PalettedContainer<BlockState> changed = original.copy();
                PalettedContainer<BlockState> kept = changed.copy();
                List<BlockState> paletteBefore = palette(original);
                Object shared = data(original);
                check(data(changed) == shared && data(kept) == shared, "a copy has data of its own");

                write.accept(original);
                check(original.get(0, 0, 0) != before.getFirst(), () -> name + " has changed nothing");
                check(data(changed) == shared && blocks(changed).equals(before)
                                && palette(changed).equals(paletteBefore),
                        () -> name + " on a section of " + different + " blocks has changed its copy");

                List<BlockState> inOriginal = blocks(original);
                write.accept(changed);
                check(blocks(changed).equals(inOriginal),
                        () -> name + " does something else to a copy of " + different + " blocks");
                check(data(original) != data(changed) && words(original) != words(changed),
                        () -> name + " has left a copy of " + different + " blocks with its original");
                check(data(kept) == shared && blocks(kept).equals(before) && palette(kept).equals(paletteBefore),
                        () -> name + " on a copy of " + different + " blocks has changed another copy");

                // The first one after a packet may copy once more.
                original.set(1, 0, 0, original.get(0, 0, 0));
                Object own = data(original);
                original.set(1, 0, 0, original.get(0, 0, 0));
                check(data(original) == own, () -> "a section is copied again after " + name);

                List<BlockState> inLater = blocks(original);
                PalettedContainer<BlockState> later = original.copy();
                original.set(2, 0, 0, state(FIRST_NEW_ID + 1));
                check(data(later) == own && blocks(later).equals(inLater),
                        () -> "a section that had data of its own after " + name + " has changed its next copy");
            });
        }
    }

    /**
     * Into the original and into the copy, as they are and after both have set a block to what it was. That gives each
     * data of its own, but those of a single block still have the same palette.
     */
    private void checkReads() {
        for (int different : READ_BLOCKS) {
            for (boolean isWritten : new boolean[] {false, true}) {
                String name = different + " blocks" + (isWritten ? " after a write" : "");
                List<PalettedContainer<BlockState>> pair = this.sharedPair(different, isWritten);
                this.checkRead("the original of " + name, pair.getFirst(), pair.getLast(), different);
                pair = this.sharedPair(different, isWritten);
                this.checkRead("the copy of " + name, pair.getLast(), pair.getFirst(), different);

                pair = this.sharedPair(different, isWritten);
                this.checkTruncated("the original of " + name, pair.getFirst(), pair.getLast(), different);
                pair = this.sharedPair(different, isWritten);
                this.checkTruncated("the copy of " + name, pair.getLast(), pair.getFirst(), different);
            }
        }
    }

    /** An original and its copy. */
    private List<PalettedContainer<BlockState>> sharedPair(int differentBlocks, boolean isWritten) {
        PalettedContainer<BlockState> original = this.section(0, differentBlocks);
        PalettedContainer<BlockState> copy = original.copy();
        if (isWritten) {
            original.set(0, 0, 0, original.get(0, 0, 0));
            copy.set(0, 0, 0, copy.get(0, 0, 0));
        }
        return List.of(original, copy);
    }

    /**
     * Loaded as from the disk first, which leaves out the air that each section here begins with. So it is as wide as
     * a section with as many blocks from the first id on, and vanilla would read into the data that is there.
     */
    private FriendlyByteBuf packet(int firstId, int differentBlocks) {
        Strategy<BlockState> strategy = this.factory.blockStatesStrategy();
        PalettedContainer<BlockState> loaded =
                PalettedContainer.unpack(strategy, this.section(firstId, differentBlocks).pack(strategy)).getOrThrow();
        FriendlyByteBuf packet = new FriendlyByteBuf(Unpooled.buffer());
        try {
            loaded.write(packet);
            return packet;
        } catch (RuntimeException | Error failure) {
            packet.release();
            throw failure;
        }
    }

    private void checkRead(String name, PalettedContainer<BlockState> reader, PalettedContainer<BlockState> other,
            int differentBlocks) {
        List<BlockState> inOther = blocks(other);
        FriendlyByteBuf packet = this.packet(FIRST_NEW_ID, differentBlocks);
        try {
            check(packet.getByte(0) == reader.bitsPerEntry(), () -> "a packet is not as wide as " + name);
            reader.read(packet);
        } finally {
            packet.release();
        }
        List<BlockState> inReader = blocks(reader);
        check(inReader.equals(blocks(this.section(FIRST_NEW_ID, differentBlocks))),
                () -> name + " has other blocks than the packet");
        check(blocks(other).equals(inOther), () -> "a packet for " + name + " has changed the other section");

        // What came with a packet is shared like anything else.
        PalettedContainer<BlockState> later = reader.copy();
        FriendlyByteBuf second = this.packet(0, differentBlocks);
        try {
            reader.read(second);
        } finally {
            second.release();
        }
        check(blocks(later).equals(inReader), () -> "a second packet for " + name + " has changed a later copy");

        reader.set(0, 0, 0, state(FIRST_NEW_ID + 1));
        check(blocks(later).equals(inReader) && blocks(other).equals(inOther),
                () -> "a write after the packets for " + name + " has changed another section");
    }

    /** Without everything, after the width, within the palette or the blocks, and without the last byte. */
    private void checkTruncated(String name, PalettedContainer<BlockState> reader,
            PalettedContainer<BlockState> other, int differentBlocks) {
        List<BlockState> before = blocks(reader);
        Object data = data(reader);
        FriendlyByteBuf packet = this.packet(FIRST_NEW_ID, differentBlocks);
        try {
            int bytes = packet.readableBytes();
            for (int length : new int[] {0, 1, 2, bytes / 2, bytes - 1}) {
                FriendlyByteBuf truncated = new FriendlyByteBuf(packet.slice(0, length));
                boolean isRefused = false;
                try {
                    reader.read(truncated);
                } catch (IndexOutOfBoundsException refused) {
                    isRefused = true;
                }
                check(isRefused, () -> length + " of " + bytes + " bytes for " + name + " were read");
                check(data(reader) == data && blocks(reader).equals(before),
                        () -> length + " of " + bytes + " bytes have changed " + name);
                check(Reflection.get(OWNER, reader) == null, () -> name + " stays locked after a truncated packet");
                check(blocks(other).equals(before),
                        () -> "a truncated packet for " + name + " has changed the other");
            }
        } finally {
            packet.release();
        }

        reader.set(0, 0, 0, state(FIRST_NEW_ID));
        check(reader.get(0, 0, 0) == state(FIRST_NEW_ID), () -> "nobody can write to " + name + " after a failure");
        check(blocks(other).equals(before), () -> "a later write to " + name + " has changed the other");
    }

    /** Its writes pass the lock, but must not pass the copy. */
    private void checkTerrainOwner() {
        ProtoChunk chunk = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, this.level, this.factory, null);
        PalettedContainer<BlockState> states = chunk.getSection(0).getStates();
        try (TerrainWrites _ = TerrainWrites.begin(chunk)) {
            fill(states, 0, 16);
            List<BlockState> before = blocks(states);
            PalettedContainer<BlockState> copy = states.copy();
            check(data(copy) == data(states), "the copy of an owned section has data of its own");

            fill(states, 1, 15);
            check(blocks(copy).equals(before), "the owner of a section has changed its copy");
        }
    }

    /** The first writes of both meet, and two more threads copy a third container that nobody writes to. */
    private void checkTogether() {
        for (int race = 0; race < RACES; race++) {
            PalettedContainer<BlockState> original = this.section(0, 16);
            List<BlockState> before = blocks(original);
            PalettedContainer<BlockState> changed = original.copy();
            PalettedContainer<BlockState> kept = changed.copy();

            Threads.runTogether(4, THREAD_LIMIT, index -> {
                PalettedContainer<BlockState> own = switch (index) {
                    case 0 -> original;
                    case 1 -> changed;
                    default -> kept.copy();
                };
                fill(own, index, 1);
                check(blocks(own).stream().allMatch(state -> state == state(index)),
                        "a section has blocks of another thread");
                check(blocks(kept).equals(before), "a copy that nobody writes to has changed");
            });
            check(blocks(original).stream().allMatch(state -> state == state(0))
                    && blocks(changed).stream().allMatch(state -> state == state(1)),
                    "a section has lost the blocks of its owner");
        }
    }

    /** Returns the message of the failure. */
    private static String checkRefused(Runnable use, String message) {
        try {
            use.run();
        } catch (IllegalStateException refused) {
            return refused.getMessage();
        }
        throw new AssertionError(message);
    }

    /** Two threads stand in the middle of their copies of one section while a third one tries all that locks it. */
    private void checkWritersDuringCopy() {
        PalettedContainer<BlockState> section = this.section(0, 16);
        List<BlockState> before = blocks(section);
        FriendlyByteBuf other = new FriendlyByteBuf(Unpooled.buffer());
        this.section(FIRST_NEW_ID, 16).write(other);

        CountDownLatch copying = new CountDownLatch(2);
        CountDownLatch tried = new CountDownLatch(1);
        List<Runnable> uses = List.of(
                () -> section.set(0, 0, 0, state(1)),
                () -> section.getAndSet(0, 0, 0, state(1)),
                () -> section.read(other),
                () -> section.write(other),
                () -> section.pack(this.factory.blockStatesStrategy()),
                section::acquire);

        try (InterruptedCopies _ = InterruptedCopies.begin(section, () -> {
            copying.countDown();
            Threads.await(tried, "nobody has tried to write");
        })) {
            Threads.runTogether(3, THREAD_LIMIT, index -> {
                if (index < 2) {
                    check(blocks(section.copy()).equals(before), "a copy has blocks of a refused write");
                    return;
                }

                try {
                    Threads.await(copying, "two threads cannot copy a section together");
                    for (Runnable use : uses) {
                        String message = checkRefused(use, "a section is open while it is copied");
                        check(message.contains("copied by 2 ") && message.contains(Thread.currentThread().getName()),
                                () -> "a collision does not name the copies and the thread: " + message);
                    }
                } finally {
                    tried.countDown();
                }
            });
        } finally {
            other.release();
        }

        check(Reflection.get(OWNER, section) == null, "a section stays locked after its copies");
        check(blocks(section).equals(before), "a refused write has changed a section");
        PalettedContainer<BlockState> copy = section.copy();
        section.set(0, 0, 0, state(1));
        check(blocks(copy).equals(before), "a write after the copies has changed one");
    }

    /** The other thread fails at once and shares nothing. The owner goes on, and may copy the section itself. */
    private void checkCopyDuringWrite() {
        PalettedContainer<BlockState> section = this.section(0, 16);
        Object own = data(section);
        Thread owner = Thread.currentThread();

        section.acquire();
        Threads.runTogether(1, THREAD_LIMIT, index -> {
            String message = checkRefused(section::copy, "a section is copied while another thread has it");
            check(message.contains(owner.getName()) && message.contains(Thread.currentThread().getName()),
                    () -> "a collision does not name both threads: " + message);
        });
        check(Reflection.get(OWNER, section) == owner, "a refused copy has taken the section from its owner");
        section.getAndSetUnchecked(0, 0, 0, state(1));
        check(data(section) == own, "a refused copy has shared the section");

        List<BlockState> before = blocks(section);
        PalettedContainer<BlockState> copy = section.copy();
        check(Reflection.get(OWNER, section) == owner, "the owner has lost its section to its own copy");
        section.getAndSetUnchecked(0, 0, 0, state(2));
        section.release();
        check(blocks(copy).equals(before), "the owner of a section has changed its copy");
    }

    /** Fails after the original is marked as shared, which must neither lock it nor keep anybody from writing. */
    private void checkFailedCopy() {
        PalettedContainer<BlockState> section = this.section(0, 16);
        List<BlockState> before = blocks(section);
        IllegalStateException failure = new IllegalStateException("the checks fail this copy");
        try (InterruptedCopies _ = InterruptedCopies.begin(section, () -> {
            throw failure;
        })) {
            check(checkRefused(section::copy, "an interrupted copy was made").equals(failure.getMessage()),
                    "a copy has failed for another reason");
            check(Reflection.get(OWNER, section) == null, "a section stays locked after a failed copy");

            section.acquire();
            try {
                check(checkRefused(section::copy, "an interrupted copy was made").equals(failure.getMessage()),
                        "the owner's copy has failed for another reason");
                check(Reflection.get(OWNER, section) == Thread.currentThread(), "a failed copy released the owner");
            } finally {
                section.release();
            }
        }

        check(blocks(section).equals(before), "a failed copy has changed a section");
        PalettedContainer<BlockState> copy = section.copy();
        section.set(0, 0, 0, state(1));
        check(section.get(0, 0, 0) == state(1), "nobody can write after a failed copy");
        check(blocks(copy).equals(before), "a write after a failed copy has changed the next one");
    }

    /** The memory of the palette and the array has to come with the first write, and not with the copy. */
    private void checkAllocation() {
        PalettedContainer<BlockState> air = this.factory.createForBlockStates();
        long least = allocatedBytes(() -> this.made = air.copy());
        for (int different : DIFFERENT_BLOCKS) {
            PalettedContainer<BlockState> original = this.section(0, different);
            long array = (long) words(original).length * Long.BYTES;
            long copied = allocatedBytes(() -> this.made = original.copy());
            long written = allocatedBytes(() -> {
                PalettedContainer<BlockState> copy = original.copy();
                copy.set(0, 0, 0, state(1));
                this.made = copy;
            });
            System.out.println("SHARED_WORDS blocks=" + different + " copiedBytes=" + copied + " writtenBytes="
                    + written + " arrayBytes=" + array);
            check(copied == least, () -> "a copy of " + different + " blocks takes " + copied
                    + " bytes, and one of air " + least);
            check(written - copied >= array, () -> "a copy of " + different + " blocks takes " + copied
                    + " bytes, and " + written + " once it was written to");
        }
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

    /** One row at the bottom of the section and one at the top, so that both halves of its array change. */
    private void placeRows(BlockState bottom, BlockState top) {
        for (int x = NEAR; x <= FAR; x++) {
            BlockPos lower = CHUNK.getBlockAt(x, SECTION_Y, NEAR);
            BlockPos upper = CHUNK.getBlockAt(x, SECTION_Y + WIDTH - 1, FAR);
            this.level.setBlock(lower, bottom, Block.UPDATE_ALL);
            this.level.setBlock(upper, top, Block.UPDATE_ALL);
        }
    }

    /**
     * As in a save: the server copies a loaded section and goes on, and another thread reads the copy. All of it
     * happens within one step, so nothing else changes the section between the copy and the blocks set here.
     */
    private void checkLoadedSection() {
        LevelChunk chunk = Objects.requireNonNull(this.level.getChunkSource().getChunkNow(CHUNK.x(), CHUNK.z()),
                "the chunk is gone in spite of its ticket");
        LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(SECTION_Y));
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        this.placeRows(stone, dirt);

        List<BlockState> before = blocks(section.getStates());
        PalettedContainer<BlockState> copy = section.copy().getStates();
        check(data(copy) == data(section.getStates()), "the copy of a loaded section has data of its own");

        HalfWritten written = new HalfWritten();
        PalettedContainer<BlockState> read = this.factory.createForBlockStates();
        try {
            written.retain();
            CompletableFuture<Void> reading = CompletableFuture.runAsync(() -> {
                try {
                    copy.write(written);
                } finally {
                    written.release();
                }
            }, reader -> Thread.ofPlatform().daemon().name("Section Copy Reader").start(reader));
            try {
                Threads.await(written.halfDone, "nobody has read half of the copy");
                // Both are in the palette, so vanilla writes them into the array that is there.
                this.placeRows(dirt, stone);
            } finally {
                written.changed.countDown();
            }
            reading.orTimeout(THREAD_LIMIT.toSeconds(), TimeUnit.SECONDS).join();

            check(section.getBlockState(NEAR, 0, NEAR) == dirt && section.getBlockState(FAR, WIDTH - 1, FAR) == stone,
                    "the section has not changed");
            read.read(written);
        } finally {
            written.release();
        }
        check(blocks(read).equals(before), "a copy was read with later blocks of its section");
        check(blocks(copy).equals(before), "a copy has changed with its section");

        // The other way round, with a copy of what the section has become.
        List<BlockState> after = blocks(section.getStates());
        PalettedContainer<BlockState> changed = section.copy().getStates();
        fill(changed, 0, 16);
        check(blocks(section.getStates()).equals(after), "a loaded section has changed with its copy");
    }
}
