package com.synsenetwork.vanadium.entity;

import com.synsenetwork.vanadium.concurrent.StripedLocks;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.jctools.maps.NonBlockingHashMapLong;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.function.LongFunction;

/**
 * Entity sections of one level, replacing {@code EntitySectionStorage}'s hash map and AVL tree. Readers (every AI
 * entity query, on every worker) take no lock and allocate nothing, except for a huge box; writers serialize.
 *
 * <p>The only map is chunk key → {@link Column}, an immutable snapshot of that column's sections sorted by packed Y
 * bits. A change publishes a new column, so a reader sees each column either wholly before or wholly after any write:
 * never a Y without its section, nor a section paired with a removed or replaced key. A box query costs one map read
 * per chunk column in the box (or in the level, if that has fewer), and a key lookup one map read plus a scan of that
 * column's few sections.
 *
 * <p>Visit order matches vanilla's sorted section keys: X ascending, then Z and Y each in the unsigned order of their
 * packed bits (non-negative ascending, then negative ascending).
 *
 * <p>Every column also has a slot in a dense array, so whole-level scans ({@link #accessibleEntities}) can be split
 * into slot ranges and run on several threads without first walking the level to build a list.
 */
public final class EntitySectionIndex<T extends EntityAccess> {
    /**
     * By section key, held for as long as it takes to add an entity, to move it to another section or to remove it.
     * Each of these is several steps: the section may be created, and is removed when its last entity leaves, so that
     * another entity could end up in one that nobody finds any more. And who finds an entity that is still being added
     * waits here before removing it. Unrelated sections do not wait for each other.
     */
    public static final StripedLocks LOCKS = new StripedLocks(1024);

    private static final int INITIAL_SLOTS = 16;

    /**
     * For a box of more chunk columns than this, and than there are, a query goes through those there are and sorts
     * them, instead of looking up each column of the box: a selector may ask for a radius of 100,000 blocks.
     */
    private static final int MAX_LOOKUPS = 1024;

    private static final long[] NO_KEYS = {};
    private static final EntitySection<?>[] NO_SECTIONS = {};

    /** One chunk column's sections; never changed after publication, except for its slot. */
    static final class Column<T extends EntityAccess> {
        /** Section Ys, sorted by {@link #unsigned}. */
        private final int[] ys;
        final EntitySection<T>[] sections;

        /** Position in {@link #slots}, or -1 before it has one; read and written only under the index's lock. */
        private int slot;

        private Column(int[] ys, EntitySection<T>[] sections, int slot) {
            this.ys = ys;
            this.sections = sections;
            this.slot = slot;
        }

        private int indexOf(int y) {
            int[] ys = this.ys;
            for (int i = 0; i < ys.length; i++) {
                if (ys[i] == y) {
                    return i;
                }
            }
            return -1;
        }
    }

    private final NonBlockingHashMapLong<Column<T>> columns = new NonBlockingHashMapLong<>();

    /** Sections; written under the lock, read without it, as are the next two. */
    private volatile int size;

    /**
     * Every column, at its {@link Column#slot}, up to {@link #slotCount}. A column replaced by a write takes over its
     * predecessor's slot; a removed one is replaced by the last slot's column. Scans that read it without the lock need
     * writers to be quiescent (see {@link #accessibleEntities}).
     */
    private volatile @Nullable Column<T>[] slots = newSlots(INITIAL_SLOTS);
    private volatile int slotCount;

    /**
     * Entities seen per slot by the latest whole-level scan, to split the next one evenly (a hint: stale or missing
     * entries only unbalance the split). Written by scanning threads, each to its own slots.
     */
    private volatile int[] slotWeights = {};

    public @Nullable EntitySection<T> get(long key) {
        Column<T> column = this.columns.get(chunkKey(key));
        if (column == null) {
            return null;
        }

        int at = column.indexOf(SectionPos.y(key));
        return at < 0 ? null : column.sections[at];
    }

    /**
     * The section at {@code key}, created if absent. {@code create} runs under this index's lock and must not call
     * back into it; the new section is published only after it returns.
     */
    public EntitySection<T> getOrCreate(long key, LongFunction<EntitySection<T>> create) {
        EntitySection<T> existing = this.get(key);
        if (existing != null) {
            return existing;
        }

        synchronized (this) {
            long chunk = chunkKey(key);
            int y = SectionPos.y(key);
            Column<T> column = this.columns.get(chunk);
            int at = column == null ? -1 : column.indexOf(y);
            if (at >= 0) {
                return column.sections[at];
            }

            EntitySection<T> section = create.apply(key);
            this.publish(chunk, inserted(column, y, section));
            this.size++;
            return section;
        }
    }

    public synchronized void remove(long key) {
        long chunk = chunkKey(key);
        Column<T> column = this.columns.get(chunk);
        int at = column == null ? -1 : column.indexOf(SectionPos.y(key));
        if (at < 0) {
            return;
        }

        if (column.ys.length == 1) {
            this.columns.remove(chunk);
            this.releaseSlot(column.slot);
        } else {
            this.publish(chunk, removed(column, at));
        }
        this.size--;
    }

    public int size() {
        return this.size;
    }

    /**
     * {@code EntitySectionStorage.forEachAccessibleNonEmptySection}: the sections near {@code box}, in vanilla order.
     */
    public void forEachAccessibleNonEmpty(AABB box, AbortableIterationConsumer<EntitySection<T>> output) {
        this.walk(box, output, null, null);
    }

    /**
     * {@code EntitySectionStorage.getEntities}: each section's {@code getEntities} for {@code box} (and {@code type},
     * when not null) over the sections {@link #forEachAccessibleNonEmpty} visits, in that order, until {@code output}
     * aborts. Vanilla builds a capturing section lambda per query; the query is passed down instead, allocating
     * nothing.
     */
    public <U extends T> void getEntities(AABB box, @Nullable EntityTypeTest<T, U> type,
                                          AbortableIterationConsumer<U> output) {
        this.walk(box, null, type, output);
    }

    /** Hands each section to {@code sections} if that isn't null, otherwise asks it for its {@code entities}. */
    private <U extends T> void walk(AABB box, @Nullable AbortableIterationConsumer<EntitySection<T>> sections,
                                    @Nullable EntityTypeTest<T, U> type,
                                    @Nullable AbortableIterationConsumer<U> entities) {
        // Vanilla's section box around a query box: two blocks wider, four blocks lower.
        int minX = SectionPos.posToSectionCoord(box.minX - 2);
        int minY = SectionPos.posToSectionCoord(box.minY - 4);
        int minZ = SectionPos.posToSectionCoord(box.minZ - 2);
        int maxX = SectionPos.posToSectionCoord(box.maxX + 2);
        int maxY = SectionPos.posToSectionCoord(box.maxY);
        int maxZ = SectionPos.posToSectionCoord(box.maxZ + 2);

        int depth = maxZ - minZ + 1;
        long area = (maxX - minX + 1L) * depth;
        if (area > MAX_LOOKUPS && area > this.slotCount) {
            for (long key : this.sortedColumns(minX, minZ, maxX, maxZ)) {
                if (visit(this.columns.get(chunkKey(key)), minY, maxY, box, sections, type, entities)) {
                    return;
                }
            }
            return;
        }

        // Z in unsigned packed order: from 0 on, if the box gets there, and then the negative ones.
        int firstZ = minZ < 0 && maxZ >= 0 ? 0 : minZ;
        for (int x = minX; x <= maxX; x++) {
            for (int i = 0; i < depth; i++) {
                int z = firstZ + i;
                Column<T> column = this.columns.get(ChunkPos.pack(x, z > maxZ ? z - depth : z));
                if (visit(column, minY, maxY, box, sections, type, entities)) {
                    return;
                }
            }
        }
    }

    /** The columns there are between two chunks, as the keys of their sections at Y 0, in vanilla order. */
    private long[] sortedColumns(int minX, int minZ, int maxX, int maxZ) {
        LongList keys = new LongArrayList();
        NonBlockingHashMapLong<Column<T>>.IteratorLong chunks = this.columns.new IteratorLong();
        while (chunks.hasNext()) {
            long chunk = chunks.nextLong();
            int x = ChunkPos.getX(chunk);
            int z = ChunkPos.getZ(chunk);
            if (x >= minX && x <= maxX && z >= minZ && z <= maxZ) {
                keys.add(SectionPos.asLong(x, 0, z));
            }
        }
        long[] sorted = keys.toLongArray();
        Arrays.sort(sorted);
        return sorted;
    }

    /** One column of a {@link #walk}. Returns true when the visitor asked to abort. */
    @SuppressWarnings("unchecked")
    private static <T extends EntityAccess, U extends T> boolean visit(
            @Nullable Column<T> column, int minY, int maxY, AABB box,
            @Nullable AbortableIterationConsumer<EntitySection<T>> sections, @Nullable EntityTypeTest<T, U> type,
            @Nullable AbortableIterationConsumer<U> entities) {
        if (column == null) {
            return false;
        }

        for (int i = 0; i < column.ys.length; i++) {
            int y = column.ys[i];
            EntitySection<T> section = column.sections[i];
            if (y < minY || y > maxY || section.isEmpty() || !section.getStatus().isAccessible()) {
                continue;
            }

            Continuation next;
            if (sections != null) {
                next = sections.accept(section);
            } else if (type == null) {
                next = section.getEntities(box, (AbortableIterationConsumer<T>) entities);
            } else {
                next = section.getEntities(type, box, entities);
            }
            if (next.shouldAbort()) {
                return true;
            }
        }
        return false;
    }

    /** Section keys in one chunk column, in vanilla order. */
    public long[] sectionKeysInChunk(long chunkKey) {
        Column<T> column = this.columns.get(chunkKey);
        if (column == null) {
            return NO_KEYS;
        }

        int x = ChunkPos.getX(chunkKey);
        int z = ChunkPos.getZ(chunkKey);
        long[] keys = new long[column.ys.length];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = SectionPos.asLong(x, column.ys[i], z);
        }
        return keys;
    }

    /**
     * Sections in one chunk column, in vanilla order, as they were when this was called. Do not modify the array.
     */
    @SuppressWarnings("unchecked")
    public EntitySection<T>[] sectionsInChunk(long chunkKey) {
        Column<T> column = this.columns.get(chunkKey);
        return column == null ? (EntitySection<T>[]) NO_SECTIONS : column.sections;
    }

    /**
     * Entities of every accessible, non-empty section, column by column in slot order; for whole-level scans such as
     * spawn counting. Splittable into slot ranges while no section is created or removed.
     */
    public ColumnScan<T> accessibleEntities() {
        return new ColumnScan<>(this);
    }

    /** The column slots as they are now: a stable view while no section is created or removed. */
    @Nullable Column<T>[] columnSlots() {
        return this.slots;
    }

    int columnSlotCount() {
        return this.slotCount;
    }

    /** {@link #slotWeights}, with room for {@code slots} of them. */
    int[] slotWeights(int slots) {
        int[] weights = this.slotWeights;
        if (weights.length < slots) {
            weights = Arrays.copyOf(weights, this.slots.length);
            this.slotWeights = weights;
        }
        return weights;
    }

    public LongSet chunksWithSections() {
        LongSet chunks = new LongOpenHashSet();
        NonBlockingHashMapLong<Column<T>>.IteratorLong keys = this.columns.new IteratorLong();
        while (keys.hasNext()) {
            chunks.add(keys.nextLong());
        }
        return chunks;
    }

    /** Publishes {@code column}, in its predecessor's slot or, for a new column, in a new last slot. */
    private void publish(long chunk, Column<T> column) {
        if (column.slot < 0) {
            column.slot = this.slotCount;
            if (column.slot == this.slots.length) {
                this.slots = Arrays.copyOf(this.slots, column.slot * 2);
            }
            this.slots[column.slot] = column;
            this.slotCount = column.slot + 1;
        } else {
            this.slots[column.slot] = column;
        }
        this.columns.put(chunk, column);
    }

    /** Moves the last slot's column into the emptied {@code slot}. */
    private void releaseSlot(int slot) {
        int last = this.slotCount - 1;
        Column<T> moved = this.slots[last];
        moved.slot = slot;
        this.slots[slot] = moved;
        this.slots[last] = null;
        this.slotCount = last;
    }

    /** {@code column}, or none yet, with one more section, in the same slot. */
    private static <T extends EntityAccess> Column<T> inserted(@Nullable Column<T> column, int y,
                                                               EntitySection<T> section) {
        if (column == null) {
            EntitySection<T>[] sections = newSections(1);
            sections[0] = section;
            return new Column<>(new int[]{y}, sections, -1);
        }

        int size = column.ys.length;
        int at = 0;
        while (at < size && unsigned(column.ys[at]) < unsigned(y)) {
            at++;
        }

        int[] ys = Arrays.copyOf(column.ys, size + 1);
        ys[at] = y;
        System.arraycopy(column.ys, at, ys, at + 1, size - at);
        EntitySection<T>[] sections = Arrays.copyOf(column.sections, size + 1);
        sections[at] = section;
        System.arraycopy(column.sections, at, sections, at + 1, size - at);
        return new Column<>(ys, sections, column.slot);
    }

    /** {@code column} without its section at {@code at}, in the same slot. */
    private static <T extends EntityAccess> Column<T> removed(Column<T> column, int at) {
        int size = column.ys.length - 1;
        int[] ys = Arrays.copyOf(column.ys, size);
        System.arraycopy(column.ys, at + 1, ys, at, size - at);
        EntitySection<T>[] sections = Arrays.copyOf(column.sections, size);
        System.arraycopy(column.sections, at + 1, sections, at, size - at);
        return new Column<>(ys, sections, column.slot);
    }

    @SuppressWarnings("unchecked")
    private static <T extends EntityAccess> @Nullable Column<T>[] newSlots(int size) {
        return (Column<T>[]) new Column<?>[size];
    }

    @SuppressWarnings("unchecked")
    private static <T extends EntityAccess> EntitySection<T>[] newSections(int size) {
        return (EntitySection<T>[]) new EntitySection<?>[size];
    }

    private static long chunkKey(long sectionKey) {
        return ChunkPos.pack(SectionPos.x(sectionKey), SectionPos.z(sectionKey));
    }

    /** Y's position in vanilla's packed section key order. */
    private static int unsigned(int y) {
        return y & 0xFFFFF;
    }
}
