package com.synsenetwork.vanadium.palette;

import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * The ids that occur in the storage of one section, for a pack that reads the packed longs directly. Vanilla unpacks
 * all entries into an {@code int[]} first, which for the blocks of a section takes 16 KiB.
 *
 * <p>Belongs to one call of {@code PalettedContainer.pack}, which holds the container's lock. The storage must not
 * change before {@link #pack} returns, and the result shares nothing with it.
 */
public final class UsedIds {
    /** The widest entries of a section with a palette of its own. Wider ones are ids of the whole registry. */
    private static final int MAX_BITS = 8;

    private static final short UNUSED = -1;

    private final BitStorage storage;

    /** In the order of their first entries, which is that of the saved palette. Only the first {@link #count}. */
    private final short[] inOrder;
    private int count;

    /** The id in the saved palette by that in the storage, or {@link #UNUSED}. */
    private final short[] newIds;

    private UsedIds(BitStorage storage) {
        this.storage = storage;
        this.inOrder = new short[1 << storage.getBits()];
        this.newIds = new short[1 << storage.getBits()];
        Arrays.fill(this.newIds, UNUSED);
    }

    /** Null if the entries are too wide or not laid out as vanilla does it, and have to be unpacked. */
    public static @Nullable UsedIds find(BitStorage storage) {
        int bits = storage.getBits();
        if (bits > MAX_BITS || bits > 0 && !(storage instanceof SimpleBitStorage)) {
            return null;
        }

        UsedIds ids = new UsedIds(storage);
        if (bits == 0) {
            ids.note(0);
        } else {
            ids.readAll();
        }
        return ids;
    }

    private void readAll() {
        long[] words = this.storage.getRaw();
        int bits = this.storage.getBits();
        int entriesPerWord = Long.SIZE / bits;
        int mask = (1 << bits) - 1;
        int left = this.storage.getSize();

        for (int i = 0; left > 0; i++) {
            long word = words[i];
            // What is above the last entry can be anything in a loaded section, and is no id.
            int entries = Math.min(entriesPerWord, left);
            left -= entries;
            if (i > 0 && word == words[i - 1]) {
                continue;
            }

            for (int entry = 0; entry < entries; entry++) {
                this.note((int) word & mask);
                word >>>= bits;
            }
        }
    }

    private void note(int id) {
        if (this.newIds[id] == UNUSED) {
            this.newIds[id] = 0;
            this.inOrder[this.count++] = (short) id;
        }
    }

    /** Enough for all of them in one palette. */
    public int bits() {
        return Mth.ceillog2(this.count);
    }

    /**
     * Adds the values to the palette that is saved, and remembers their ids there. A loaded palette can have the same
     * value twice, which gets one id. Fails as vanilla does for an id without a value.
     */
    public <T> void renumber(Palette<T> palette, Palette<T> saved) {
        PaletteResize<T> noResize = PaletteResize.noResizeExpected();
        for (int i = 0; i < this.count; i++) {
            int id = this.inOrder[i];
            this.newIds[id] = (short) saved.idFor(palette.valueFor(id), noResize);
        }
    }

    /**
     * All entries with their ids in the saved palette. After {@link #renumber}.
     *
     * @param bits of each entry, at least 1
     */
    public SimpleBitStorage pack(int bits, int entryCount) {
        long[] words = this.storage.getRaw();
        int oldBits = this.storage.getBits();
        int oldMask = (1 << oldBits) - 1;
        int nextWord = 0;
        long word = 0;
        int leftInWord = 0;

        SimpleBitStorage packed = new SimpleBitStorage(bits, entryCount);
        long[] packedWords = packed.getRaw();
        int entriesPerWord = Long.SIZE / bits;
        int left = entryCount;
        for (int i = 0; i < packedWords.length; i++) {
            int entries = Math.min(entriesPerWord, left);
            left -= entries;

            long packedWord = 0;
            for (int entry = 0; entry < entries; entry++) {
                if (leftInWord == 0) {
                    word = words[nextWord++];
                    leftInWord = Long.SIZE / oldBits;
                }
                packedWord |= (long) this.newIds[(int) word & oldMask] << entry * bits;
                word >>>= oldBits;
                leftInWord--;
            }
            packedWords[i] = packedWord;
        }
        return packed;
    }
}
