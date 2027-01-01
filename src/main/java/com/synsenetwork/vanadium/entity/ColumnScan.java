package com.synsenetwork.vanadium.entity;

import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.Predicate;

/**
 * Entities of the accessible, non-empty sections of one {@link EntitySectionIndex}, for whole-level scans (Lithium's
 * chunk-aware spawn counting), read through the index's column slots as they were at construction. Iterating it, or a
 * {@link #range} of slots, works on any thread while no section is created or removed (a counting wave runs nothing
 * else); concatenating consecutive ranges visits the same entities in the same order as one full pass. Each range
 * records how many entities each of its columns held, so the next scan's {@link #split} is balanced without walking the
 * level first.
 */
public final class ColumnScan<T extends EntityAccess> implements Iterable<T> {
    /** Iterates column by column, then section by section; records each finished column's entity count. */
    private static final class Range<T extends EntityAccess> implements Iterator<T> {
        private final EntitySectionIndex.@Nullable Column<T>[] slots;
        private final int[] weights;
        private final int to;
        private final @Nullable Predicate<? super T> filter;

        /** The next column's. */
        private int slot;

        /** The current column's, or null before it and once it is finished. */
        private EntitySection<T> @Nullable [] sections;
        private int nextSection;
        private @Nullable Iterator<T> entities;

        /** Entities seen so far in the current column. */
        private int seen;
        private @Nullable T next;

        private Range(ColumnScan<T> scan, int from, int to, @Nullable Predicate<? super T> filter) {
            this.slots = scan.slots;
            this.weights = scan.weights;
            this.slot = from;
            this.to = to;
            this.filter = filter;
        }

        @Override
        public boolean hasNext() {
            if (this.next == null) {
                this.next = this.advance();
            }
            return this.next != null;
        }

        @Override
        public T next() {
            if (!this.hasNext()) {
                throw new NoSuchElementException();
            }

            T entity = this.next;
            this.next = null;
            return entity;
        }

        private @Nullable T advance() {
            while (true) {
                Iterator<T> entities = this.entities;
                if (entities != null && entities.hasNext()) {
                    T entity = entities.next();
                    this.seen++;
                    if (this.filter == null || this.filter.test(entity)) {
                        return entity;
                    }

                    continue;
                }

                this.entities = null;
                if (this.sections != null) {
                    if (this.nextSection < this.sections.length) {
                        EntitySection<T> section = this.sections[this.nextSection++];
                        if (!section.isEmpty() && section.getStatus().isAccessible()) {
                            this.entities = section.storage.iterator();
                        }
                        continue;
                    }

                    // Column finished: its slot is the one before.
                    this.weights[this.slot - 1] = this.seen;
                    this.sections = null;
                }
                if (this.slot >= this.to) {
                    return null;
                }

                EntitySectionIndex.Column<T> column = this.slots[this.slot++];
                // Null only for a scan that raced a removal (writers not quiescent): nothing to visit there.
                if (column != null) {
                    this.sections = column.sections;
                    this.nextSection = 0;
                    this.seen = 0;
                }
            }
        }
    }

    private final EntitySectionIndex.@Nullable Column<T>[] slots;
    private final int size;

    /** Entities per slot as of the previous scan (0 when unknown). Shared with that scan's ranges. */
    private final int[] weights;

    ColumnScan(EntitySectionIndex<T> index) {
        this.slots = index.columnSlots();
        this.size = Math.min(index.columnSlotCount(), this.slots.length);
        this.weights = index.slotWeights(this.size);
    }

    /** Column slots in this scan. */
    public int size() {
        return this.size;
    }

    @Override
    public Iterator<T> iterator() {
        return new Range<>(this, 0, this.size, null);
    }

    /**
     * Entities {@code from} until {@code to} of the slot order that pass {@code filter}. Each call to
     * {@code iterator()} is one pass.
     */
    public Iterable<T> range(int from, int to, @Nullable Predicate<? super T> filter) {
        return () -> new Range<>(this, from, to, filter);
    }

    /** Entities of the previous scan, or of every slot this scan has not seen yet (each counted as 0). */
    public long weight() {
        long total = 0;
        for (int i = 0; i < this.size; i++) {
            total += this.weights[i];
        }
        return total;
    }

    /**
     * Range bounds {@code 0 = b0, b1, …, bn = size} cutting the slots into at most {@code parts} ranges of about equal
     * cost, where a column costs {@code columnCost} plus its previous entity count. A column is never split, so one
     * crowded column may still make its range the longest.
     */
    public int[] split(int parts, int columnCost) {
        if (parts <= 1 || this.size <= 1) {
            return new int[]{0, this.size};
        }

        long total = this.weight() + (long) this.size * columnCost;
        int ranges = Math.min(parts, this.size);
        int[] bounds = new int[ranges + 1];
        int part = 1;
        long cost = 0;
        for (int i = 0; i < this.size; i++) {
            cost += this.weights[i] + columnCost;
            // Close a range once the running cost reaches the next equal share, keeping one slot per later range.
            if (part < ranges && cost * ranges >= total * part && this.size - (i + 1) >= ranges - part) {
                bounds[part++] = i + 1;
            }
        }
        bounds[part] = this.size;
        return part == ranges ? bounds : Arrays.copyOf(bounds, part + 1);
    }
}
