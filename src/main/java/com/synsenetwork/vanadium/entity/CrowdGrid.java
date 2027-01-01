package com.synsenetwork.vanadium.entity;

import com.synsenetwork.vanadium.tick.TickThread;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;

/**
 * A crowded entity section's members binned into cells (2×4×2 blocks: 8×4×8 per section) by the cells their bounding
 * box overlaps, so a small box query reads only the members of the cells it overlaps instead of every entity's box. It
 * only prefilters: each candidate still gets vanilla's test on its live box (and type, and the caller's predicate), so
 * a query returns what vanilla's scan of the section could have.
 *
 * <p>Invariant (no false negatives): whenever no move is deleting old cells, each member is listed in every cell its
 * entity's current box overlaps, clamped to the section. Box coordinates map to cells monotonically, so a box that
 * intersects the query box overlaps a cell the query visits.
 *
 * <p>Per-cell lists are immutable arrays sorted by {@link Member#order}, replaced by compare-and-set:
 * <ul>
 * <li>Adds and removes run under this monitor together with the section's own list ({@link #addLocked},
 * {@link #removeLocked}).
 * <li>A box write whose cells change runs without a lock: {@link Member#beginMove} inserts into the new cells before
 * the box write, and {@link Member#endMove} opens {@link #seq}, deletes from any vacated cells, and closes it.
 * Inserting into new cells never causes a false negative, so {@link #seq} is only open across the tiny cell-deletion
 * window, and not at all when the new range covers the old one.
 * </ul>
 *
 * <p>Readers have three paths:
 * <ul>
 * <li>Single-cell queries are wait-free: a box contained in one cell cannot suffer the multi-cell jumper race, so one
 * volatile read of the cell suffices, with a check afterwards that the grid was still valid.
 * <li>Two-cell queries validate both cell arrays under {@link #seq} and merge the two, which are sorted already.
 * <li>Larger queries (up to {@link #MAX_QUERY_CELLS}) collect the cells into a buffer of the thread ({@link Scratch}),
 * validate {@link #seq}, sort by {@link Member#order} and deduplicate.
 * </ul>
 *
 * <p>The only box writers are the entity's owner and writers inside its {@code Interactions} scope
 * ({@code EntityMixin}), so one member's moves never overlap. Writes that ran unprotected after an ownership timeout or
 * cycle break are counted: a grid built before the count changed is bypassed and rebuilt.
 */
public final class CrowdGrid<T extends EntityAccess> {
    /** Extra reads after one that a cell-deleting write overlapped, before falling back to the scan. */
    private static final int RETRIES = 3;

    /** Queries over more cells than this scan the section instead: the prefilter would not save much. */
    private static final int MAX_QUERY_CELLS = 64;

    private static final int CELLS = 8 * 4 * 8;

    /** The low bits of {@link #seq} count open writes, those above completed ones, {@link #VERSION} each. */
    private static final int OPEN_BITS = 24;
    private static final long OPEN_MASK = (1L << OPEN_BITS) - 1;
    private static final long VERSION = 1L << OPEN_BITS;

    /** A range without any cell: it covers none, and {@link #hull} with it leaves a range as it is. */
    private static final int NO_RANGE = pack(7, 0, 3, 0, 7, 0);

    private static final Member<?>[] EMPTY = {};
    private static final VarHandle SEQ;

    static {
        try {
            SEQ = MethodHandles.lookup().findVarHandle(CrowdGrid.class, "seq", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** One entity's registration. Whoever writes its box calls {@link #beginMove} before and {@link #endMove} after. */
    public static final class Member<T extends EntityAccess> {
        final CrowdGrid<T> grid;
        private final T entity;

        /** Position in the section's list order. */
        private final long order;

        /** The cells this member is listed in while no move of it is open; written by the member's owner. */
        private volatile int range;

        /** The target range of this member's open move, or {@link #NO_RANGE}. */
        private volatile int target = NO_RANGE;

        /** Set under the grid's monitor on removal or drop. */
        private volatile boolean removed;

        private Member(CrowdGrid<T> grid, T entity, long order) {
            this.grid = grid;
            this.entity = entity;
            this.order = order;
        }

        /**
         * Before {@code box} becomes the entity's: lists the member in the new cells without locking the section or
         * opening {@link #seq}. Returns false when there is nothing to maintain (a box that stays in its cells, a
         * removed member, a dead grid); otherwise the caller writes the box and then calls {@link #endMove}.
         */
        public boolean beginMove(AABB box) {
            int next = this.grid.rangeOf(box);
            int current = this.range;
            if (next == current || this.grid.dead || this.removed) {
                return false;
            }

            this.target = next;
            this.grid.insertAll(next, current, this);
            if (this.grid.dead || this.removed) {
                this.target = NO_RANGE;
                return false;
            }
            return true;
        }

        /**
         * After the box write that {@link #beginMove} prepared: leaves any vacated cells while {@link #seq} is open.
         */
        public void endMove() {
            int next = this.target;
            if (next == NO_RANGE) {
                return;
            }

            int current = this.range;
            if (this.grid.dead || this.removed) {
                this.target = NO_RANGE;
            } else if (covers(next, current)) {
                this.range = next;
                this.target = NO_RANGE;
            } else {
                this.grid.open();
                try {
                    this.grid.deleteAll(current, next, this);
                    this.range = next;
                    this.target = NO_RANGE;
                } finally {
                    this.grid.close();
                }
            }
        }

        /** The entity's box has no cells to keep any more. */
        private void detach() {
            CrowdAccess access = (CrowdAccess) this.entity;
            if (access.vanadium$crowd() == this) {
                access.vanadium$setCrowd(null);
            }
        }
    }

    /**
     * A thread's buffer for the candidates of a query over many cells ({@link TickThread#crowdScratch}); a query within
     * a query gets its own.
     */
    private static final class Scratch<T extends EntityAccess> {
        private static final int INITIAL_CAPACITY = 64;

        /** Up to so many are sorted by insertion. */
        private static final int INSERTION_CUTOFF = 24;

        private static final ThreadLocal<Scratch<?>> LOCAL = ThreadLocal.withInitial(Scratch::new);

        private Member<T>[] items = newArray(INITIAL_CAPACITY);

        /** The left half of what is being merged. */
        private Member<T>[] left = newArray(INITIAL_CAPACITY);

        private int size;
        private boolean busy;

        /** This thread's, or a new one for a query within a query. {@link #release} gives it back. */
        @SuppressWarnings("unchecked")
        private static <T extends EntityAccess> Scratch<T> take() {
            Scratch<?> scratch;
            if (Thread.currentThread() instanceof TickThread worker) {
                if (worker.crowdScratch == null) {
                    worker.crowdScratch = new Scratch<>();
                }
                scratch = (Scratch<?>) worker.crowdScratch;
            } else {
                scratch = LOCAL.get();
            }

            if (scratch.busy) {
                scratch = new Scratch<>();
            }
            scratch.busy = true;
            return (Scratch<T>) scratch;
        }

        private void addAll(Member<T>[] list) {
            if (list.length == 0) {
                return;
            }

            int needed = this.size + list.length;
            if (needed > this.items.length) {
                this.items = Arrays.copyOf(this.items, Math.max(this.items.length * 2, needed));
            }
            System.arraycopy(list, 0, this.items, this.size, list.length);
            this.size = needed;
        }

        /** By list order; one member may sit in several visited cells. */
        private void sortAndDedupe() {
            this.sort(0, this.size);

            Member<T>[] items = this.items;
            int kept = 0;
            for (int i = 0; i < this.size; i++) {
                if (kept == 0 || items[kept - 1] != items[i]) {
                    items[kept++] = items[i];
                }
            }
            Arrays.fill(items, kept, this.size, null);
            this.size = kept;
        }

        /** A merge sort of {@code from} until {@code to}. */
        private void sort(int from, int to) {
            if (to - from <= INSERTION_CUTOFF) {
                this.insertionSort(from, to);
                return;
            }

            int middle = (from + to) >>> 1;
            this.sort(from, middle);
            this.sort(middle, to);
            if (this.items[middle - 1].order > this.items[middle].order) {
                this.merge(from, middle, to);
            }
        }

        private void insertionSort(int from, int to) {
            Member<T>[] items = this.items;
            for (int i = from + 1; i < to; i++) {
                Member<T> item = items[i];
                int j = i;
                while (j > from && items[j - 1].order > item.order) {
                    items[j] = items[j - 1];
                    j--;
                }
                items[j] = item;
            }
        }

        private void merge(int from, int middle, int to) {
            int leftSize = middle - from;
            if (this.left.length < leftSize) {
                this.left = newArray(this.items.length);
            }
            Member<T>[] items = this.items;
            Member<T>[] left = this.left;
            System.arraycopy(items, from, left, 0, leftSize);

            // Once the left half is used up, what is left of the right one is in place.
            int fromLeft = 0;
            int fromRight = middle;
            for (int i = from; fromLeft < leftSize; i++) {
                if (fromRight < to && left[fromLeft].order > items[fromRight].order) {
                    items[i] = items[fromRight++];
                } else {
                    items[i] = left[fromLeft++];
                }
            }
            Arrays.fill(left, 0, leftSize, null);
        }

        private void clear() {
            Arrays.fill(this.items, 0, this.size, null);
            this.size = 0;
        }

        private void release() {
            this.clear();
            this.busy = false;
        }
    }

    private final double originX;
    private final double originY;
    private final double originZ;

    /** How many entity writes ran without their owner's lock, and how many had when this grid was built. */
    private final LongSupplier unprotectedWrites;
    private final long epoch;

    private final AtomicReferenceArray<Member<T>[]> cells = new AtomicReferenceArray<>(CELLS);

    /** Open cell-deleting writes in the low {@link #OPEN_BITS} bits, completed writes above. */
    private volatile long seq;

    /** Set once, under this monitor; a dead grid keeps a write open in {@link #seq} forever. */
    private volatile boolean dead;

    /** Under this monitor, as is the next. */
    private final Map<T, Member<T>> members = new Reference2ObjectOpenHashMap<>();
    private long nextOrder;

    CrowdGrid(long sectionKey, LongSupplier unprotectedWrites) {
        this.originX = SectionPos.sectionToBlockCoord(SectionPos.x(sectionKey));
        this.originY = SectionPos.sectionToBlockCoord(SectionPos.y(sectionKey));
        this.originZ = SectionPos.sectionToBlockCoord(SectionPos.z(sectionKey));
        this.unprotectedWrites = unprotectedWrites;
        this.epoch = unprotectedWrites.getAsLong();
        this.clearCells();
    }

    /** Registers {@code entity}, just added to the section's list; the caller holds this monitor. */
    public void addLocked(T entity) {
        if (this.dead) {
            return;
        }
        if (!(entity instanceof CrowdAccess access) || this.members.containsKey(entity)) {
            // Not trackable, or listed twice (vanilla's list allows it): only vanilla's scan is right.
            this.dropLocked();
            return;
        }

        this.open();
        try {
            Member<T> member = new Member<>(this, entity, this.nextOrder++);
            member.range = this.rangeOf(entity.getBoundingBox());
            this.insertAll(member.range, NO_RANGE, member);
            this.members.put(entity, member);
            access.vanadium$setCrowd(member);
        } finally {
            this.close();
        }
    }

    /** Unregisters {@code entity}, just removed from the section's list; the caller holds this monitor. */
    public void removeLocked(T entity) {
        if (this.dead) {
            return;
        }

        Member<T> member = this.members.remove(entity);
        if (member == null) {
            return;
        }

        this.open();
        try {
            member.removed = true;
            // The target is read first: a move that ends meanwhile sets the range before it takes the target back.
            this.deleteAll(hull(member.target, member.range), NO_RANGE, member);
            member.detach();
        } finally {
            this.close();
        }
    }

    /** Stops indexing for good: readers fall back from now on, and members stop maintaining it. */
    void dropLocked() {
        if (this.dead) {
            return;
        }

        this.dead = true;
        this.open();
        for (Member<T> member : this.members.values()) {
            member.removed = true;
            member.detach();
        }
        this.members.clear();
        this.clearCells();
    }

    boolean isDead() {
        return this.dead;
    }

    /** Whether a write ran unprotected since this grid was built, so that a member may be missing in a cell. */
    boolean isOutdated() {
        return this.unprotectedWrites.getAsLong() != this.epoch;
    }

    /**
     * Vanilla's {@code EntitySection.getEntities(AABB, consumer)} over the cells {@code box} overlaps; null when a
     * write overlapped the read or the box covers too much of the section, and the caller must scan the section.
     *
     * <p>Kept small, with the paths for two and for many cells in methods of their own, so that the JIT can inline it.
     * What follows for entities of any type and for those of one type is written twice, so that the calls of each
     * kind's consumers keep a type profile of their own.
     */
    public @Nullable Continuation query(AABB box, AbortableIterationConsumer<T> output) {
        int range = this.rangeOf(box);
        int count = count(range);
        if (count == 1) {
            Member<T>[] list = this.readCell(firstCell(range));
            return list == null ? null : scan(list, 0, box, output);
        }
        if (count == 2) {
            return this.queryTwo(range, null, box, output);
        }
        if (count > MAX_QUERY_CELLS) {
            return null;
        }
        return this.queryMany(range, box, output);
    }

    /**
     * Vanilla's typed {@code EntitySection.getEntities}, as {@link #query(AABB, AbortableIterationConsumer)}; the
     * caller has checked that the section has entities of the type's class.
     */
    public <U extends T> @Nullable Continuation query(EntityTypeTest<T, U> type, AABB box,
                                                      AbortableIterationConsumer<? super U> output) {
        int range = this.rangeOf(box);
        int count = count(range);
        if (count == 1) {
            Member<T>[] list = this.readCell(firstCell(range));
            return list == null ? null : scan(list, 0, type, box, output);
        }
        if (count == 2) {
            return this.queryTwo(range, type, box, output);
        }
        if (count > MAX_QUERY_CELLS) {
            return null;
        }
        return this.queryMany(range, type, box, output);
    }

    /** A cell's list, or null if the grid may not know every member; checked after the read, as a drop empties it. */
    private Member<T> @Nullable [] readCell(int cell) {
        Member<T>[] list = this.cells.get(cell);
        return this.dead || this.isOutdated() ? null : list;
    }

    /** @param type null for entities of any */
    @SuppressWarnings("unchecked")
    private <U extends T> @Nullable Continuation queryTwo(int range, @Nullable EntityTypeTest<T, U> type, AABB box,
                                                          AbortableIterationConsumer<? super U> output) {
        if (this.dead) {
            return null;
        }

        for (int attempt = 0; attempt <= RETRIES; attempt++) {
            long start = this.seq;
            if ((start & OPEN_MASK) != 0) {
                Thread.onSpinWait();
                continue;
            }

            Member<T>[] first = this.cells.get(firstCell(range));
            Member<T>[] second = this.cells.get(lastCell(range));
            if (this.seq != start) {
                continue;
            }
            if (this.isOutdated()) {
                return null;
            }
            return type == null
                    ? merge(first, second, box, (AbortableIterationConsumer<T>) output)
                    : merge(first, second, type, box, output);
        }
        return null;
    }

    private @Nullable Continuation queryMany(int range, AABB box, AbortableIterationConsumer<T> output) {
        Scratch<T> scratch = Scratch.take();
        try {
            if (!this.collect(range, scratch)) {
                return null;
            }

            Member<T>[] found = scratch.items;
            int size = scratch.size;
            for (int i = 0; i < size; i++) {
                T entity = found[i].entity;
                if (entity.getBoundingBox().intersects(box) && output.accept(entity).shouldAbort()) {
                    return Continuation.ABORT;
                }
            }
            return Continuation.CONTINUE;
        } finally {
            scratch.release();
        }
    }

    private <U extends T> @Nullable Continuation queryMany(int range, EntityTypeTest<T, U> type, AABB box,
                                                           AbortableIterationConsumer<? super U> output) {
        Scratch<T> scratch = Scratch.take();
        try {
            if (!this.collect(range, scratch)) {
                return null;
            }

            Class<? extends T> base = type.getBaseClass();
            Member<T>[] found = scratch.items;
            int size = scratch.size;
            for (int i = 0; i < size; i++) {
                T entity = found[i].entity;
                U cast = base.isInstance(entity) ? type.tryCast(entity) : null;
                if (cast != null && entity.getBoundingBox().intersects(box) && output.accept(cast).shouldAbort()) {
                    return Continuation.ABORT;
                }
            }
            return Continuation.CONTINUE;
        } finally {
            scratch.release();
        }
    }

    /**
     * Puts the members of the range's cells into {@code scratch}, or returns false when a write overlapped the read.
     */
    private boolean collect(int range, Scratch<T> scratch) {
        if (this.dead) {
            return false;
        }

        for (int attempt = 0; attempt <= RETRIES; attempt++) {
            long start = this.seq;
            if ((start & OPEN_MASK) != 0) {
                Thread.onSpinWait();
                continue;
            }

            for (int x = minX(range); x <= maxX(range); x++) {
                for (int z = minZ(range); z <= maxZ(range); z++) {
                    for (int y = minY(range); y <= maxY(range); y++) {
                        scratch.addAll(this.cells.get(cell(x, y, z)));
                    }
                }
            }
            if (this.seq != start) {
                scratch.clear();
                continue;
            }
            if (this.isOutdated()) {
                return false;
            }

            scratch.sortAndDedupe();
            return true;
        }
        return false;
    }

    /** Vanilla's test on the live box of each member in {@code list} from {@code from} on. */
    private static <T extends EntityAccess> Continuation scan(Member<T>[] list, int from, AABB box,
                                                              AbortableIterationConsumer<T> output) {
        for (int i = from; i < list.length; i++) {
            T entity = list[i].entity;
            if (entity.getBoundingBox().intersects(box) && output.accept(entity).shouldAbort()) {
                return Continuation.ABORT;
            }
        }
        return Continuation.CONTINUE;
    }

    private static <T extends EntityAccess, U extends T> Continuation scan(
            Member<T>[] list, int from, EntityTypeTest<T, U> type, AABB box,
            AbortableIterationConsumer<? super U> output) {
        Class<? extends T> base = type.getBaseClass();
        for (int i = from; i < list.length; i++) {
            T entity = list[i].entity;
            U cast = base.isInstance(entity) ? type.tryCast(entity) : null;
            if (cast != null && entity.getBoundingBox().intersects(box) && output.accept(cast).shouldAbort()) {
                return Continuation.ABORT;
            }
        }
        return Continuation.CONTINUE;
    }

    /** {@link #scan} of two cells in list order; a member that lies in both is listed in both, and comes once. */
    private static <T extends EntityAccess> Continuation merge(Member<T>[] first, Member<T>[] second, AABB box,
                                                               AbortableIterationConsumer<T> output) {
        int i = 0;
        int j = 0;
        while (i < first.length && j < second.length) {
            Member<T> member = first[i].order <= second[j].order ? first[i] : second[j];
            if (first[i] == member) {
                i++;
            }
            if (second[j] == member) {
                j++;
            }

            T entity = member.entity;
            if (entity.getBoundingBox().intersects(box) && output.accept(entity).shouldAbort()) {
                return Continuation.ABORT;
            }
        }
        return i < first.length ? scan(first, i, box, output) : scan(second, j, box, output);
    }

    private static <T extends EntityAccess, U extends T> Continuation merge(
            Member<T>[] first, Member<T>[] second, EntityTypeTest<T, U> type, AABB box,
            AbortableIterationConsumer<? super U> output) {
        Class<? extends T> base = type.getBaseClass();
        int i = 0;
        int j = 0;
        while (i < first.length && j < second.length) {
            Member<T> member = first[i].order <= second[j].order ? first[i] : second[j];
            if (first[i] == member) {
                i++;
            }
            if (second[j] == member) {
                j++;
            }

            T entity = member.entity;
            U cast = base.isInstance(entity) ? type.tryCast(entity) : null;
            if (cast != null && entity.getBoundingBox().intersects(box) && output.accept(cast).shouldAbort()) {
                return Continuation.ABORT;
            }
        }
        return i < first.length ? scan(first, i, type, box, output) : scan(second, j, type, box, output);
    }

    private void open() {
        SEQ.getAndAdd(this, 1L);
    }

    private void close() {
        SEQ.getAndAdd(this, VERSION - 1);
    }

    /** Lists {@code member} in the cells of {@code range}, except those in {@code listed}, where it is already. */
    private void insertAll(int range, int listed, Member<T> member) {
        for (int x = minX(range); x <= maxX(range); x++) {
            for (int z = minZ(range); z <= maxZ(range); z++) {
                for (int y = minY(range); y <= maxY(range); y++) {
                    if (!contains(listed, x, y, z)) {
                        this.insert(cell(x, y, z), member);
                    }
                }
            }
        }
    }

    /** Takes {@code member} out of the cells of {@code range}, except those in {@code kept}. */
    private void deleteAll(int range, int kept, Member<T> member) {
        for (int x = minX(range); x <= maxX(range); x++) {
            for (int z = minZ(range); z <= maxZ(range); z++) {
                for (int y = minY(range); y <= maxY(range); y++) {
                    if (!contains(kept, x, y, z)) {
                        this.delete(cell(x, y, z), member);
                    }
                }
            }
        }
    }

    private void insert(int cell, Member<T> member) {
        while (true) {
            Member<T>[] list = this.cells.get(cell);
            int at = list.length;
            while (at > 0 && list[at - 1].order > member.order) {
                at--;
            }
            if (at > 0 && list[at - 1] == member) {
                return;
            }

            Member<T>[] next = newArray(list.length + 1);
            System.arraycopy(list, 0, next, 0, at);
            next[at] = member;
            System.arraycopy(list, at, next, at + 1, list.length - at);
            if (this.cells.compareAndSet(cell, list, next)) {
                return;
            }
        }
    }

    private void delete(int cell, Member<T> member) {
        while (true) {
            Member<T>[] list = this.cells.get(cell);
            int at = 0;
            while (at < list.length && list[at] != member) {
                at++;
            }
            if (at == list.length) {
                return;
            }

            Member<T>[] next = emptyArray();
            if (list.length > 1) {
                next = newArray(list.length - 1);
                System.arraycopy(list, 0, next, 0, at);
                System.arraycopy(list, at + 1, next, at, next.length - at);
            }
            if (this.cells.compareAndSet(cell, list, next)) {
                return;
            }
        }
    }

    private void clearCells() {
        for (int i = 0; i < CELLS; i++) {
            this.cells.set(i, emptyArray());
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends EntityAccess> Member<T>[] emptyArray() {
        return (Member<T>[]) EMPTY;
    }

    @SuppressWarnings("unchecked")
    private static <T extends EntityAccess> Member<T>[] newArray(int length) {
        return (Member<T>[]) new Member<?>[length];
    }

    /** The packed cells {@code box} overlaps, clamped to this section. */
    private int rangeOf(AABB box) {
        return pack(
                horizontal(box.minX - this.originX), horizontal(box.maxX - this.originX),
                vertical(box.minY - this.originY), vertical(box.maxY - this.originY),
                horizontal(box.minZ - this.originZ), horizontal(box.maxZ - this.originZ));
    }

    /** 2-block cells; NaN maps to 0 (it intersects nothing anyway). */
    private static int horizontal(double offset) {
        double cell = Math.floor(offset * 0.5);
        if (!(cell > 0)) {
            return 0;
        }
        return cell >= 7 ? 7 : (int) cell;
    }

    /** 4-block cells. */
    private static int vertical(double offset) {
        double cell = Math.floor(offset * 0.25);
        if (!(cell > 0)) {
            return 0;
        }
        return cell >= 3 ? 3 : (int) cell;
    }

    private static int cell(int x, int y, int z) {
        return (x * 8 + z) * 4 + y;
    }

    /** A range of cells: X and Z bounds in 3 bits each, then Y bounds in 2 bits each. */
    private static int pack(int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        return minX | (maxX << 3) | (minZ << 6) | (maxZ << 9) | (minY << 12) | (maxY << 14);
    }

    private static int minX(int range) {
        return range & 7;
    }

    private static int maxX(int range) {
        return (range >>> 3) & 7;
    }

    private static int minZ(int range) {
        return (range >>> 6) & 7;
    }

    private static int maxZ(int range) {
        return (range >>> 9) & 7;
    }

    private static int minY(int range) {
        return (range >>> 12) & 3;
    }

    private static int maxY(int range) {
        return (range >>> 14) & 3;
    }

    private static int count(int range) {
        return (maxX(range) - minX(range) + 1) * (maxZ(range) - minZ(range) + 1) * (maxY(range) - minY(range) + 1);
    }

    private static int firstCell(int range) {
        return cell(minX(range), minY(range), minZ(range));
    }

    private static int lastCell(int range) {
        return cell(maxX(range), maxY(range), maxZ(range));
    }

    private static boolean contains(int range, int x, int y, int z) {
        return x >= minX(range) && x <= maxX(range)
                && z >= minZ(range) && z <= maxZ(range)
                && y >= minY(range) && y <= maxY(range);
    }

    /** True when every cell in {@code inner} is also in {@code outer}. */
    private static boolean covers(int outer, int inner) {
        return minX(outer) <= minX(inner) && maxX(outer) >= maxX(inner)
                && minY(outer) <= minY(inner) && maxY(outer) >= maxY(inner)
                && minZ(outer) <= minZ(inner) && maxZ(outer) >= maxZ(inner);
    }

    /** The smallest range that covers both. */
    private static int hull(int a, int b) {
        return pack(
                Math.min(minX(a), minX(b)), Math.max(maxX(a), maxX(b)),
                Math.min(minY(a), minY(b)), Math.max(maxY(a), maxY(b)),
                Math.min(minZ(a), minZ(b)), Math.max(maxZ(a), maxZ(b)));
    }
}
