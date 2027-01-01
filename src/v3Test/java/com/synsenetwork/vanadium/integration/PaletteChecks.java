package com.synsenetwork.vanadium.integration;

import com.mojang.serialization.Codec;
import com.sun.management.ThreadMXBean;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.PalettedContainerRO.PackedData;
import net.minecraft.world.level.chunk.Strategy;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.stream.LongStream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The sections of generated chunks, and some made for this, are saved exactly as vanilla's {@code pack} does it, and
 * read back the same. Vanilla's {@code reencodeContents}, which nothing changes, is the reference. All of it happens
 * on copies, as in a save, so the world stays as it is.
 */
final class PaletteChecks {
    /** Far from everyone and from the chunks of the other checks, in each level. */
    private static final ChunkPos FAR = new ChunkPos(-410, 370);

    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);
    private static final int TICKET_RADIUS = 1;
    private static final Duration LOADING_LIMIT = Duration.ofSeconds(120);

    /** On both sides of each width. Those with more than 256 blocks are vanilla's own work. */
    private static final int[] USED_BLOCKS = {1, 2, 3, 15, 16, 17, 32, 33, 128, 129, 255, 256, 257, 1000};
    private static final int[] USED_BIOMES = {1, 2, 3, 4, 5, 8, 9, 16, 17, 33};

    /** What vanilla's array of a section's blocks takes without its header. */
    private static final long UNPACKED_BYTES = 4096L * Integer.BYTES;

    /** The smallest of them counts, because the first ones also load classes. */
    private static final int MEASURED_PACKS = 32;

    private static final Field DATA = Reflection.field(PalettedContainer.class, "data");
    private static final Field STORAGE = Reflection.field(DATA.getType(), "storage");
    private static final Field PALETTE = Reflection.field(DATA.getType(), "palette");
    private static final Field DETECTOR = Reflection.field(PalettedContainer.class, "threadingDetector");
    private static final Field DETECTOR_LOCK = Reflection.field(ThreadingDetector.class, "lock");
    private static final Method REENCODE = Reflection.method(PalettedContainer.class, "reencodeContents",
            BitStorage.class, Palette.class, Palette.class);
    private static final Method CONFIGURATION =
            Reflection.method(Strategy.class, "getConfigurationForPaletteSize", int.class);

    private final MinecraftServer server;

    PaletteChecks(MinecraftServer server) {
        this.server = server;
    }

    void schedule(TickedChecks checks) {
        checks.then("palettes: pack every width of blocks and biomes", this::checkMadeSections);
        checks.then("palettes: pack without unpacking", this::checkAllocation);

        checks.then("palettes: ask for chunks of all levels", () -> this.server.getAllLevels().forEach(level ->
                level.getChunkSource().addTicketWithRadius(TICKET, FAR, TICKET_RADIUS)));
        checks.await("palettes: the chunks are there", LOADING_LIMIT, this::areLoaded);
        checks.then("palettes: pack the sections of the chunks", this::checkGeneratedSections);
        checks.then("palettes: remove the tickets", () -> this.server.getAllLevels().forEach(level ->
                level.getChunkSource().removeTicketWithRadius(TICKET, FAR, TICKET_RADIUS)));
    }

    private boolean areLoaded() {
        for (ServerLevel level : this.server.getAllLevels()) {
            if (!ChunkPos.rangeClosed(FAR, TICKET_RADIUS).allMatch(pos ->
                    level.getChunkSource().getChunkNow(pos.x(), pos.z()) != null)) {
                return false;
            }
        }
        return true;
    }

    private void checkGeneratedSections() {
        for (ServerLevel level : this.server.getAllLevels()) {
            ChunkPos.rangeClosed(FAR, TICKET_RADIUS).forEach(pos -> {
                LevelChunk chunk = Objects.requireNonNull(level.getChunkSource().getChunkNow(pos.x(), pos.z()),
                        "a chunk is gone in spite of its ticket");
                for (LevelChunkSection section : chunk.getSections()) {
                    checkSection(level.palettedContainerFactory(), section.copy());
                }
            });
        }
    }

    private static void checkSection(PalettedContainerFactory factory, LevelChunkSection section) {
        checkPack(section.getStates(), factory.blockStatesStrategy(), factory.blockStatesContainerCodec(), 16);
        checkPack((PalettedContainer<Holder<Biome>>) section.getBiomes(), factory.biomeStrategy(),
                factory.biomeContainerCodec(), 4);
    }

    /**
     * Each after a fill with other values, so that the palettes start with some that no longer occur, and again as it
     * is once it is loaded, with a palette that fits exactly.
     */
    private void checkMadeSections() {
        PalettedContainerFactory factory = this.server.overworld().palettedContainerFactory();
        for (int used : USED_BLOCKS) {
            PalettedContainer<BlockState> container = blocks(factory, used);
            checkPack(container, factory.blockStatesStrategy(), factory.blockStatesContainerCodec(), 16);
            checkPack(reloaded(container, factory.blockStatesStrategy()), factory.blockStatesStrategy(),
                    factory.blockStatesContainerCodec(), 16);
        }

        IdMap<Holder<Biome>> biomes = factory.biomeStrategy().globalMap();
        for (int used : USED_BIOMES) {
            check(used < biomes.size(), "the server has too few biomes");
            PalettedContainer<Holder<Biome>> container = factory.createForBiomes();
            fill(container, biomes, 4, 1, biomes.size() - 1);
            fill(container, biomes, 4, used, 0);
            checkPack(container, factory.biomeStrategy(), factory.biomeContainerCodec(), 4);
            checkPack(reloaded(container, factory.biomeStrategy()), factory.biomeStrategy(),
                    factory.biomeContainerCodec(), 4);
        }
    }

    private static <T> PalettedContainer<T> reloaded(PalettedContainer<T> container, Strategy<T> strategy) {
        return PalettedContainer.unpack(strategy, packedByVanilla(container, strategy)).getOrThrow();
    }

    private static PalettedContainer<BlockState> blocks(PalettedContainerFactory factory, int used) {
        PalettedContainer<BlockState> container = factory.createForBlockStates();
        fill(container, Block.BLOCK_STATE_REGISTRY, 16, 3, 2000);
        fill(container, Block.BLOCK_STATE_REGISTRY, 16, used, 0);
        return container;
    }

    /** @param firstId of the values, of which the last is set first */
    private static <T> void fill(PalettedContainer<T> container, IdMap<T> values, int width, int used, int firstId) {
        for (int i = 0; i < width * width * width; i++) {
            container.set(i % width, i / (width * width), i / width % width,
                    values.byIdOrThrow(firstId + used - 1 - i % used));
        }
    }

    private static <T, C extends PalettedContainerRO<T>> void checkPack(PalettedContainer<T> container,
            Strategy<T> strategy, Codec<C> codec, int width) {
        PackedData<T> expected = packedByVanilla(container, strategy);
        long[] expectedWords = words(expected);

        // A lock that stays would hold up the second one.
        for (int run = 0; run < 2; run++) {
            PackedData<T> packed = container.pack(strategy);
            check(packed.bitsPerEntry() == expected.bitsPerEntry(), () -> "packed with " + packed.bitsPerEntry()
                    + " bits instead of " + expected.bitsPerEntry());
            check(packed.storage().isPresent() == expected.storage().isPresent(), "the storage is there or not");
            check(Arrays.equals(expectedWords, words(packed)), "the packed entries differ from vanilla's");
            checkSame(expected.paletteEntries(), packed.paletteEntries());
            Semaphore lock = Reflection.get(DETECTOR_LOCK, Reflection.get(DETECTOR, container));
            check(lock.availablePermits() == 1, "the container's lock was not released once");
        }

        checkReadsBack(container, codec, width);
    }

    private static <T> void checkSame(List<T> expected, List<T> actual) {
        check(expected.size() == actual.size(), () -> actual.size() + " values instead of " + expected.size());
        for (int i = 0; i < expected.size(); i++) {
            int index = i;
            check(expected.get(i) == actual.get(i), () -> "value " + index + " is " + actual.get(index)
                    + " instead of " + expected.get(index));
        }
    }

    /** Through the codec and the tags of a saved chunk. */
    @SuppressWarnings("unchecked")
    private static <T, C extends PalettedContainerRO<T>> void checkReadsBack(PalettedContainer<T> container,
            Codec<C> codec, int width) {
        Tag saved = codec.encodeStart(NbtOps.INSTANCE, (C) container).getOrThrow();
        C loaded = codec.parse(NbtOps.INSTANCE, saved).getOrThrow();
        for (int i = 0; i < width * width * width; i++) {
            int index = i;
            check(container.get(i % width, i / (width * width), i / width % width)
                            == loaded.get(i % width, i / (width * width), i / width % width),
                    () -> "another value is read back at " + index);
        }
    }

    private static long[] words(PackedData<?> data) {
        return data.storage().map(LongStream::toArray).orElseGet(() -> new long[0]);
    }

    /** What vanilla's {@code pack} does between its locks. */
    private static <T> PackedData<T> packedByVanilla(PalettedContainer<T> container, Strategy<T> strategy) {
        Object data = Reflection.get(DATA, container);
        BitStorage storage = Reflection.get(STORAGE, data);
        Palette<T> palette = Reflection.get(PALETTE, data);
        HashMapPalette<T> saved = new HashMapPalette<>(storage.getBits());
        int[] contents = Reflection.call(REENCODE, null, storage, palette, saved);

        Configuration configuration = Reflection.call(CONFIGURATION, strategy, saved.getSize());
        int bits = configuration.bitsInStorage();
        Optional<LongStream> words = bits == 0 ? Optional.empty()
                : Optional.of(Arrays.stream(new SimpleBitStorage(bits, strategy.entryCount(), contents).getRaw()));
        return new PackedData<>(saved.getEntries(), words, bits);
    }

    /** Equal results would not show that vanilla's path is no longer taken. The array that is missing does. */
    private void checkAllocation() {
        PalettedContainerFactory factory = this.server.overworld().palettedContainerFactory();
        Strategy<BlockState> strategy = factory.blockStatesStrategy();
        for (int used : new int[] {1, 16, 256}) {
            PalettedContainer<BlockState> blocks = reloaded(blocks(factory, used), strategy);
            long vanilla = allocatedBytes(() -> packedByVanilla(blocks, strategy));
            long vanadium = allocatedBytes(() -> blocks.pack(strategy));
            System.out.println("PALETTE_PACK blocks=" + used + " vanillaBytes=" + vanilla + " vanadiumBytes="
                    + vanadium);
            check(vanilla > UNPACKED_BYTES, "the JVM does not count allocated bytes");
            // Half of the array leaves room for the tables of UsedIds.
            check(vanilla - vanadium > UNPACKED_BYTES / 2, () -> "packing " + used + " blocks takes " + vanadium
                    + " bytes, and vanilla " + vanilla);
        }
    }

    private static long allocatedBytes(Runnable pack) {
        ThreadMXBean threads = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        long least = Long.MAX_VALUE;
        for (int i = 0; i < MEASURED_PACKS; i++) {
            long before = threads.getCurrentThreadAllocatedBytes();
            pack.run();
            least = Math.min(least, threads.getCurrentThreadAllocatedBytes() - before);
        }
        return least;
    }
}
