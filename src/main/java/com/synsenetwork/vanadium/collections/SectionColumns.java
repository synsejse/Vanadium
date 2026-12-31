package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectSets;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A {@code SectionStorage}'s sections by chunk column. Columns without points of interest, which is nearly all of them,
 * share one object, so loading one is a single write. With a write per section, the terrain around 20 players who had
 * just arrived took the server thread 1.4 s (December 2026).
 * <p>
 * Reads take no lock. A column never changes; a write replaces it.
 */
public final class SectionColumns<V> extends AbstractLong2ObjectMap<Optional<V>> {
    /** One chunk's sections from the bottom up, null where none is stored. */
    private static final class Column<V> {
        private final @Nullable Optional<V>[] sections;

        /** Which sections are not empty. */
        private final BitSet occupied;

        /** How many sections are stored. */
        private final int stored;

        private Column(@Nullable Optional<V>[] sections, BitSet occupied) {
            this.sections = sections;
            this.occupied = occupied;

            int stored = 0;
            for (Optional<V> section : sections) {
                if (section != null) {
                    stored++;
                }
            }
            this.stored = stored;
        }
    }

    private final int bottom;
    private final int height;
    private final ConcurrentLongObjectMap<Column<V>> columns = new ConcurrentLongObjectMap<>();
    private final Column<V> empty;

    /** For a world of {@code height} sections from {@code bottom} up. */
    public SectionColumns(int bottom, int height) {
        this.bottom = bottom;
        this.height = height;

        Optional<V>[] sections = this.newSections();
        Arrays.fill(sections, Optional.empty());
        this.empty = new Column<>(sections, new BitSet());
    }

    /** Stores {@code chunk}'s column without any points of interest, unless it is there. */
    public void addEmpty(long chunk) {
        this.columns.putIfAbsent(chunk, this.empty);
    }

    /**
     * Which sections of a column hold something, counted from the bottom, or null when it is not loaded, or only in
     * part: vanilla stores its sections one by one, and C2ME removes them so. Never write to it.
     */
    public @Nullable BitSet occupied(long chunk) {
        Column<V> column = this.columns.get(chunk);
        return column != null && column.stored == this.height ? column.occupied : null;
    }

    @Override
    public @Nullable Optional<V> get(long section) {
        Column<V> column = this.columns.get(chunkOf(section));
        int index = this.indexOf(section);
        return column != null && this.isInside(index) ? column.sections[index] : null;
    }

    @Override
    public @Nullable Optional<V> put(long section, Optional<V> value) {
        if (!this.isInside(this.indexOf(section))) {
            throw new IllegalArgumentException(SectionPos.of(section) + " is outside the world");
        }
        return this.write(section, value);
    }

    @Override
    public @Nullable Optional<V> remove(long section) {
        return this.isInside(this.indexOf(section)) ? this.write(section, null) : null;
    }

    private @Nullable Optional<V> write(long section, @Nullable Optional<V> value) {
        int index = this.indexOf(section);
        AtomicReference<Optional<V>> previous = new AtomicReference<>();
        this.columns.compute(chunkOf(section), (chunk, column) -> {
            Optional<V>[] sections = column != null ? column.sections.clone() : this.newSections();
            previous.set(sections[index]);
            sections[index] = value;

            BitSet occupied = column != null ? (BitSet) column.occupied.clone() : new BitSet(this.height);
            occupied.set(index, value != null && value.isPresent());

            Column<V> written = new Column<>(sections, occupied);
            return written.stored > 0 ? written : null;
        });
        return previous.get();
    }

    @SuppressWarnings("unchecked")
    private @Nullable Optional<V>[] newSections() {
        return (Optional<V>[]) new Optional<?>[this.height];
    }

    @Override
    public int size() {
        int size = 0;
        for (Column<V> column : this.columns.values()) {
            size += column.stored;
        }
        return size;
    }

    @Override
    public boolean isEmpty() {
        return this.columns.isEmpty();
    }

    /** A copy. */
    @Override
    public ObjectSet<Long2ObjectMap.Entry<Optional<V>>> long2ObjectEntrySet() {
        ObjectSet<Long2ObjectMap.Entry<Optional<V>>> entries = new ObjectOpenHashSet<>();
        for (Long2ObjectMap.Entry<Column<V>> column : this.columns.long2ObjectEntrySet()) {
            int chunkX = ChunkPos.getX(column.getLongKey());
            int chunkZ = ChunkPos.getZ(column.getLongKey());
            Optional<V>[] sections = column.getValue().sections;
            for (int i = 0; i < sections.length; i++) {
                if (sections[i] != null) {
                    entries.add(new BasicEntry<>(SectionPos.asLong(chunkX, this.bottom + i, chunkZ), sections[i]));
                }
            }
        }
        return ObjectSets.unmodifiable(entries);
    }

    private int indexOf(long section) {
        return SectionPos.y(section) - this.bottom;
    }

    private boolean isInside(int index) {
        return index >= 0 && index < this.height;
    }

    private static long chunkOf(long section) {
        return ChunkPos.pack(SectionPos.x(section), SectionPos.z(section));
    }
}
