package com.synsenetwork.vanadium.palette;

import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.core.IdMapper;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.MissingPaletteEntryException;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO.PackedData;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Against {@code pack} of Minecraft's own containers, to which no mixin is applied here. {@link #packed} takes the
 * steps of the mixin. That this is what the server runs is for the live suite.
 */
final class UsedIdsTest {
    private static final int BLOCKS = 4096;
    private static final int BIOMES = 64;
    private static final int REGISTERED = 300;

    /** On both sides of each width, and of the ids that are negative as bytes. */
    private static final int[] USED = {1, 2, 3, 4, 5, 8, 9, 16, 17, 32, 33, 64, 65, 127, 128, 129, 255, 256};

    private static final Constructor<?> CONTAINER = Reflection.constructor(PalettedContainer.class, Strategy.class,
            Configuration.class, BitStorage.class, Palette.class);
    private static final Method CONFIGURATION =
            Reflection.method(Strategy.class, "getConfigurationForPaletteSize", int.class);

    /** Equal to others of its number, but vanilla's palettes only take the same object for the same value. */
    private record Value(int number) {
    }

    private static final IdMapper<Value> REGISTRY = new IdMapper<>();

    static {
        for (int i = 0; i < REGISTERED; i++) {
            REGISTRY.add(new Value(i));
        }
    }

    private static final Strategy<Value> BLOCK_STRATEGY = Strategy.createForBlockStates(REGISTRY);
    private static final Strategy<Value> BIOME_STRATEGY = Strategy.createForBiomes(REGISTRY);

    private static List<Value> values(int count) {
        List<Value> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            values.add(REGISTRY.byId(i));
        }
        return values;
    }

    private static Strategy<Value> strategy(BitStorage storage) {
        return storage.getSize() == BLOCKS ? BLOCK_STRATEGY : BIOME_STRATEGY;
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainer<Value> container(BitStorage storage, Palette<Value> palette) {
        Configuration configuration = new Configuration.Simple(HashMapPalette::create, storage.getBits());
        return (PalettedContainer<Value>) Reflection.create(CONTAINER, strategy(storage), configuration, storage,
                palette);
    }

    private static PackedData<Value> packed(BitStorage storage, Palette<Value> palette) {
        UsedIds ids = UsedIds.find(storage);
        assertNotNull(ids, "the storage was refused");
        HashMapPalette<Value> saved = new HashMapPalette<>(ids.bits());
        ids.renumber(palette, saved);

        Strategy<Value> strategy = strategy(storage);
        Configuration configuration = Reflection.call(CONFIGURATION, strategy, saved.getSize());
        int bits = configuration.bitsInStorage();
        Optional<LongStream> words = bits == 0 ? Optional.empty()
                : Optional.of(Arrays.stream(ids.pack(bits, strategy.entryCount()).getRaw()));
        return new PackedData<>(saved.getEntries(), words, bits);
    }

    private static long[] words(PackedData<Value> data) {
        return data.storage().map(LongStream::toArray).orElseGet(() -> new long[0]);
    }

    /** Also that neither the storage nor its palette is changed. Returns the palette that is saved. */
    private static List<Value> assertPacksAsVanilla(BitStorage storage, Palette<Value> palette) {
        long[] before = storage.getRaw().clone();
        PackedData<Value> expected = container(storage, palette).pack(strategy(storage));
        long[] expectedWords = words(expected);

        // Twice, because a section is saved again and again.
        for (int run = 0; run < 2; run++) {
            PackedData<Value> actual = packed(storage, palette);
            assertEquals(expected.bitsPerEntry(), actual.bitsPerEntry());
            assertEquals(expected.storage().isPresent(), actual.storage().isPresent());
            assertArrayEquals(expectedWords, words(actual));
            assertEquals(expected.paletteEntries().size(), actual.paletteEntries().size());
            for (int i = 0; i < expected.paletteEntries().size(); i++) {
                assertSame(expected.paletteEntries().get(i), actual.paletteEntries().get(i), "at " + i);
            }
        }
        assertArrayEquals(before, storage.getRaw());
        return expected.paletteEntries();
    }

    /** As it is after loading, with the values that were packed. */
    private static void assertDecodes(BitStorage storage, Palette<Value> palette) {
        Strategy<Value> strategy = strategy(storage);
        PalettedContainer<Value> loaded =
                PalettedContainer.unpack(strategy, packed(storage, palette)).getOrThrow();
        int width = storage.getSize() == BLOCKS ? 16 : 4;
        for (int i = 0; i < storage.getSize(); i++) {
            assertSame(palette.valueFor(storage.get(i)),
                    loaded.get(i % width, i / (width * width), i / width % width), "at " + i);
        }
    }

    @Test
    void everyWidthAndNumberOfValues() {
        Random random = new Random(26);
        for (int size : new int[] {BLOCKS, BIOMES}) {
            for (int bits = 1; bits <= 8; bits++) {
                Palette<Value> palette = HashMapPalette.create(bits, values(1 << bits));
                for (int used : USED) {
                    if (used > 1 << bits) {
                        continue;
                    }

                    // The highest ids, in no order, and the lower ones unused.
                    SimpleBitStorage storage = new SimpleBitStorage(bits, size);
                    for (int i = 0; i < size; i++) {
                        storage.set(i, (1 << bits) - 1 - random.nextInt(used));
                    }
                    assertPacksAsVanilla(storage, palette);
                    assertDecodes(storage, palette);
                }
            }
        }
    }

    /** All values in turn, so that exactly this many are saved and the width changes where vanilla's does. */
    @Test
    void theSavedWidthFollowsTheUsedValues() {
        Palette<Value> palette = HashMapPalette.create(8, values(256));
        for (int used : USED) {
            SimpleBitStorage storage = new SimpleBitStorage(8, BLOCKS);
            for (int i = 0; i < BLOCKS; i++) {
                storage.set(i, 255 - i % used);
            }
            assertEquals(used, assertPacksAsVanilla(storage, palette).size());
            assertDecodes(storage, palette);
        }
    }

    @Test
    void oneValueHasNoStorage() {
        Value value = REGISTRY.byId(7);
        for (int size : new int[] {BLOCKS, BIOMES}) {
            BitStorage storage = new ZeroBitStorage(size);
            Palette<Value> palette = new SingleValuePalette<>(List.of(value));
            assertEquals(List.of(value), assertPacksAsVanilla(storage, palette));
            assertDecodes(storage, palette);
        }
    }

    /** One entry, first, last or at either side of a long's end, in a section of something else. */
    @Test
    void aRareValueIsFound() {
        for (int bits = 1; bits <= 8; bits++) {
            int perWord = Long.SIZE / bits;
            Palette<Value> palette = HashMapPalette.create(bits, values(1 << bits));
            for (int index : new int[] {0, 1, perWord - 1, perWord, perWord + 1, BLOCKS - perWord, BLOCKS - 1}) {
                SimpleBitStorage storage = new SimpleBitStorage(bits, BLOCKS);
                storage.set(index, (1 << bits) - 1);
                assertEquals(2, assertPacksAsVanilla(storage, palette).size());
                assertDecodes(storage, palette);
            }
        }
    }

    @Test
    void theOrderIsThatOfTheFirstEntries() {
        SimpleBitStorage storage = new SimpleBitStorage(4, BLOCKS);
        storage.fill(9);
        storage.set(0, 15);
        storage.set(5, 2);
        storage.set(6, 15);
        storage.set(4000, 0);
        List<Value> saved = assertPacksAsVanilla(storage, LinearPalette.create(4, values(16)));
        assertEquals(List.of(new Value(15), new Value(9), new Value(2), new Value(0)), saved);
    }

    /** Vanilla loads unknown blocks as the default one, which the palette can have already. */
    @Test
    void theSameValueIsSavedOnceAndAnEqualOneIsAnother() {
        Value value = REGISTRY.byId(3);
        Value equal = new Value(3);
        List<Value> entries = List.of(value, REGISTRY.byId(1), value, equal, value);
        for (Palette<Value> palette : List.of(LinearPalette.create(4, entries), HashMapPalette.create(4, entries))) {
            SimpleBitStorage storage = new SimpleBitStorage(4, BLOCKS);
            for (int i = 0; i < BLOCKS; i++) {
                storage.set(i, 4 - i % entries.size());
            }
            List<Value> saved = assertPacksAsVanilla(storage, palette);
            assertEquals(3, saved.size());
            assertSame(value, saved.get(0));
            assertSame(equal, saved.get(1));
        }
    }

    /** Longs from the disk can have bits above their last entry. Negative ones must not fill up with ones, either. */
    @Test
    void bitsBehindTheEntriesAreNoValues() {
        Random random = new Random(7);
        for (int size : new int[] {BLOCKS, BIOMES}) {
            for (int bits = 1; bits <= 8; bits++) {
                int length = new SimpleBitStorage(bits, size).getRaw().length;
                Palette<Value> palette = HashMapPalette.create(bits, values(1 << bits));
                assertPacksAsVanilla(new SimpleBitStorage(bits, size, random.longs(length).toArray()), palette);

                long[] ones = new long[length];
                Arrays.fill(ones, -1);
                assertEquals(1, assertPacksAsVanilla(new SimpleBitStorage(bits, size, ones), palette).size());
            }

            // The entries are all 0. Only what is above them isn't.
            long[] padded = new long[new SimpleBitStorage(5, size).getRaw().length];
            Arrays.fill(padded, 0xFL << 60);
            assertEquals(1, assertPacksAsVanilla(new SimpleBitStorage(5, size, padded),
                    LinearPalette.create(5, values(1))).size());
        }
    }

    /** More biomes than a palette may have are saved as wider indices, and come from ids of the registry. */
    @Test
    void biomesWithoutAPalette() {
        IdMapper<Value> few = new IdMapper<>();
        values(200).forEach(few::add);
        Palette<Value> palette = new GlobalPalette<>(few);
        for (int used : new int[] {1, 8, 9, 16, 17, 33, BIOMES}) {
            SimpleBitStorage storage = new SimpleBitStorage(8, BIOMES);
            for (int i = 0; i < BIOMES; i++) {
                storage.set(i, 199 - i % used);
            }
            assertEquals(used, assertPacksAsVanilla(storage, palette).size());
            assertDecodes(storage, palette);
        }
    }

    @Test
    void anIdWithoutAValueFailsAsInVanilla() {
        SimpleBitStorage storage = new SimpleBitStorage(4, BLOCKS);
        storage.set(100, 12);
        storage.set(200, 5);
        for (Palette<Value> palette : List.of(LinearPalette.create(4, values(2)),
                HashMapPalette.create(4, values(2)))) {
            PalettedContainer<Value> container = container(storage, palette);
            MissingPaletteEntryException expected =
                    assertThrows(MissingPaletteEntryException.class, () -> container.pack(BLOCK_STRATEGY));
            MissingPaletteEntryException actual =
                    assertThrows(MissingPaletteEntryException.class, () -> packed(storage, palette));
            assertEquals(expected.getMessage(), actual.getMessage());
        }
    }

    /** What is saved is written long after the section has changed again. */
    @Test
    void laterChangesDoNotReachWhatIsPacked() {
        SimpleBitStorage storage = new SimpleBitStorage(4, BLOCKS);
        for (int i = 0; i < BLOCKS; i++) {
            storage.set(i, i % 3);
        }
        Palette<Value> palette = LinearPalette.create(4, values(3));
        long[] expected = words(container(storage, palette).pack(BLOCK_STRATEGY));
        PackedData<Value> packed = packed(storage, palette);

        storage.fill(3);
        palette.idFor(REGISTRY.byId(40), (_, _) -> {
            throw new AssertionError("the palette is full");
        });
        assertEquals(values(3), packed.paletteEntries());
        assertArrayEquals(expected, words(packed));
    }

    @Test
    void idsOfTheWholeRegistryAreLeftToVanilla() {
        assertNotNull(UsedIds.find(new SimpleBitStorage(8, BLOCKS)));
        assertNull(UsedIds.find(new SimpleBitStorage(9, BLOCKS)));
        assertNull(UsedIds.find(new SimpleBitStorage(15, BLOCKS)));
    }
}
