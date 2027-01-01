package com.synsenetwork.vanadium.spatial;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collection;

/**
 * The entities of a crowded section by the cells of 2×4×2 blocks that their bounding boxes overlap, so that a query for
 * a small box looks only at those near it. It only leaves out entities: each one that is left gets vanilla's test on
 * its live box.
 *
 * <p>Every member has a slot, and every cell a bit per slot. Slots are given out in the order of the section's list.
 * Going through the united bits of a query's cells from the lowest up therefore finds everybody once, in vanilla's
 * order, and allocates nothing.
 *
 * <p>Invariant: a member's bit is set in all cells that its current box overlaps. What lies outside of the section
 * counts for the cells at its edge, for boxes and queries alike. {@code Entity.setBoundingBox}, the only writer of a
 * box, tells the {@link Member}.
 *
 * <p>Server thread, like the section itself. Workers have {@code MobCells}.
 */
public final class CrowdGrid<T extends EntityAccess> {
    /** In cells. */
    private static final int WIDTH = 8;
    private static final int HEIGHT = 4;
    private static final int CELLS = WIDTH * HEIGHT * WIDTH;

    /** Per block. */
    private static final double HORIZONTAL_SCALE = (double) WIDTH / SectionPos.SECTION_SIZE;
    private static final double VERTICAL_SCALE = (double) HEIGHT / SectionPos.SECTION_SIZE;

    /** A query over more cells would leave out too few entities to be worth it. */
    private static final int MAX_QUERY_CELLS = 64;

    /** An entity's place in the grid. Whoever writes its box calls {@link #moveTo}. */
    public static final class Member<T extends EntityAccess> {
        private final CrowdGrid<T> grid;
        private int slot;

        /** The cells that have its bit, as {@link CrowdGrid#rangeOf} packs them. */
        private int range;

        private Member(CrowdGrid<T> grid) {
            this.grid = grid;
        }

        public void moveTo(AABB box) {
            int range = this.grid.rangeOf(box);
            if (range != this.range) {
                this.grid.clearBits(this);
                this.range = range;
                this.grid.setBits(this);
            }
        }
    }

    /** The section's lowest corner, in blocks. */
    private final int originX;
    private final int originY;
    private final int originZ;

    /** By slot; null where a member has left. The array has 64 for each word of a cell. */
    private T[] entities;

    /** From here on no slot has been given out. */
    private int nextSlot;
    private int size;

    /** The first words of all cells, then the second words, and so on. */
    private long[] bits;

    /** Goes up whenever a bit changes. */
    private int changes;

    /** How many queries are under way: one may run inside another. Slots keep their meaning until all are done. */
    private int readers;

    private CrowdGrid(BlockPos inside, int words) {
        this.originX = SectionPos.sectionToBlockCoord(SectionPos.blockToSectionCoord(inside.getX()));
        this.originY = SectionPos.sectionToBlockCoord(SectionPos.blockToSectionCoord(inside.getY()));
        this.originZ = SectionPos.sectionToBlockCoord(SectionPos.blockToSectionCoord(inside.getZ()));
        this.entities = newArray(words);
        this.bits = new long[words * CELLS];
    }

    /**
     * Of the section's entities in the order of its list, or null if one of them can't be a member.
     *
     * @param inside any block of the section
     */
    static <T extends EntityAccess> @Nullable CrowdGrid<T> of(Collection<T> entities, BlockPos inside) {
        CrowdGrid<T> grid = new CrowdGrid<>(inside, wordsFor(entities.size()));
        for (T entity : entities) {
            if (!grid.add(entity)) {
                grid.releaseMembers();
                return null;
            }
        }
        return grid;
    }

    /**
     * Takes in who was just added to the end of the section's list. Returns false for an entity that doesn't report its
     * moves, or that is listed already, here or in another section: a mod could do that, and only vanilla's scan is
     * right then.
     */
    boolean add(T entity) {
        if (!(entity instanceof CrowdMemberAccess access) || access.vanadium$crowdMember() != null) {
            return false;
        }

        if (this.nextSlot == this.entities.length) {
            this.makeRoom();
        }
        Member<T> member = new Member<>(this);
        member.slot = this.nextSlot++;
        member.range = this.rangeOf(entity.getBoundingBox());
        this.entities[member.slot] = entity;
        this.size++;
        this.setBits(member);
        access.vanadium$setCrowdMember(member);
        return true;
    }

    void remove(T entity) {
        Member<T> member = this.memberOf(entity);
        if (member == null) {
            return;
        }

        this.clearBits(member);
        this.entities[member.slot] = null;
        this.size--;
        ((CrowdMemberAccess) entity).vanadium$setCrowdMember(null);
    }

    /** Before the grid is given up: nobody reports to it any more. */
    void releaseMembers() {
        for (int slot = 0; slot < this.nextSlot; slot++) {
            T entity = this.entities[slot];
            if (entity != null) {
                ((CrowdMemberAccess) entity).vanadium$setCrowdMember(null);
            }
        }
    }

    /** Null if the entity is not in this grid. */
    @SuppressWarnings("unchecked")
    private @Nullable Member<T> memberOf(T entity) {
        if (!(entity instanceof CrowdMemberAccess access)) {
            return null;
        }
        Member<?> member = access.vanadium$crowdMember();
        return member != null && member.grid == this ? (Member<T>) member : null;
    }

    boolean isBeingRead() {
        return this.readers > 0;
    }

    /**
     * Gives the members new slots without gaps, in the same order, and enough free ones that this stays rare. A query
     * under way knows the old slots, so then there are only more of them.
     */
    private void makeRoom() {
        if (this.isBeingRead()) {
            this.entities = Arrays.copyOf(this.entities, this.entities.length + Long.SIZE);
            this.bits = Arrays.copyOf(this.bits, this.bits.length + CELLS);
            return;
        }

        T[] old = this.entities;
        int words = wordsFor(this.size);
        this.entities = newArray(words);
        this.bits = new long[words * CELLS];
        this.nextSlot = 0;
        for (T entity : old) {
            Member<T> member = entity == null ? null : this.memberOf(entity);
            if (member != null) {
                member.slot = this.nextSlot++;
                this.entities[member.slot] = entity;
                this.setBits(member);
            }
        }
    }

    /** With room for half as many again. */
    private static int wordsFor(int entities) {
        return (entities + entities / 2) / Long.SIZE + 1;
    }

    /**
     * Vanilla's {@code EntitySection.getEntities}, or null if the box is so large that vanilla should scan its list.
     *
     * <p>The consumer may move, add and remove entities. As in vanilla's scan, those after the current one count with
     * the box that they have by then. Where vanilla's list would throw a {@code ConcurrentModificationException}, this
     * goes on with who is there.
     *
     * @param type null for entities of any
     */
    <U extends T> @Nullable Continuation query(@Nullable EntityTypeTest<T, U> type, AABB box,
                                               AbortableIterationConsumer<? super U> consumer) {
        int range = this.rangeOf(box);
        if (cellCount(range) > MAX_QUERY_CELLS) {
            return null;
        }

        this.readers++;
        try {
            return this.scan(range, type, box, consumer);
        } finally {
            this.readers--;
        }
    }

    @SuppressWarnings("unchecked")
    private <U extends T> Continuation scan(int range, @Nullable EntityTypeTest<T, U> type, AABB box,
                                            AbortableIterationConsumer<? super U> consumer) {
        // Vanilla passes only members of this class to tryCast, even for a test with a broader input type.
        Class<?> base = type == null ? null : type.getBaseClass();
        int words = (this.nextSlot + Long.SIZE - 1) / Long.SIZE;
        for (int word = 0; word < words; word++) {
            int seen = this.changes;
            long candidates = this.unite(range, word);
            while (candidates != 0) {
                int bit = Long.numberOfTrailingZeros(candidates);
                candidates &= candidates - 1;

                T entity = this.entities[word * Long.SIZE + bit];
                if (base != null && !base.isInstance(entity)) {
                    continue;
                }
                U match = type == null ? (U) entity : type.tryCast(entity);
                if (match == null || !entity.getBoundingBox().intersects(box)) {
                    continue;
                }
                if (consumer.accept(match).shouldAbort()) {
                    return Continuation.ABORT;
                }

                if (this.changes != seen) {
                    seen = this.changes;
                    // Only the slots after this one.
                    candidates = this.unite(range, word) & (-2L << bit);
                }
            }
        }
        return Continuation.CONTINUE;
    }

    /** The members in any cell of the range, as bits for the 64 slots of one word. */
    private long unite(int range, int word) {
        long[] bits = this.bits;
        int maxX = maxX(range);
        int maxY = maxY(range);
        int minZ = minZ(range);
        int maxZ = maxZ(range);
        long united = 0;
        for (int x = minX(range); x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int column = word * CELLS + column(x, z);
                for (int y = minY(range); y <= maxY; y++) {
                    united |= bits[column + y];
                }
            }
        }
        return united;
    }

    private void setBits(Member<T> member) {
        int range = member.range;
        int word = member.slot / Long.SIZE * CELLS;
        long bit = 1L << member.slot;
        for (int x = minX(range); x <= maxX(range); x++) {
            for (int z = minZ(range); z <= maxZ(range); z++) {
                for (int y = minY(range); y <= maxY(range); y++) {
                    this.bits[word + column(x, z) + y] |= bit;
                }
            }
        }
        this.changes++;
    }

    private void clearBits(Member<T> member) {
        int range = member.range;
        int word = member.slot / Long.SIZE * CELLS;
        long bit = ~(1L << member.slot);
        for (int x = minX(range); x <= maxX(range); x++) {
            for (int z = minZ(range); z <= maxZ(range); z++) {
                for (int y = minY(range); y <= maxY(range); y++) {
                    this.bits[word + column(x, z) + y] &= bit;
                }
            }
        }
        this.changes++;
    }

    @SuppressWarnings("unchecked")
    private static <T extends EntityAccess> T[] newArray(int words) {
        return (T[]) new EntityAccess[words * Long.SIZE];
    }

    /** The cells that the box overlaps: the bounds on X and Z in 3 bits each, then those on Y in 2 bits each. */
    private int rangeOf(AABB box) {
        return cell((box.minX - this.originX) * HORIZONTAL_SCALE, WIDTH)
                | cell((box.maxX - this.originX) * HORIZONTAL_SCALE, WIDTH) << 3
                | cell((box.minZ - this.originZ) * HORIZONTAL_SCALE, WIDTH) << 6
                | cell((box.maxZ - this.originZ) * HORIZONTAL_SCALE, WIDTH) << 9
                | cell((box.minY - this.originY) * VERTICAL_SCALE, HEIGHT) << 12
                | cell((box.maxY - this.originY) * VERTICAL_SCALE, HEIGHT) << 14;
    }

    /** The cast rounds towards 0 and keeps to the range of int. It makes 0 of NaN, which intersects nothing anyway. */
    private static int cell(double offset, int cells) {
        return Math.clamp((int) offset, 0, cells - 1);
    }

    /** The index of the lowest cell there. Those above follow it. */
    private static int column(int x, int z) {
        return (x * WIDTH + z) * HEIGHT;
    }

    private static int minX(int range) {
        return range & 7;
    }

    private static int maxX(int range) {
        return range >>> 3 & 7;
    }

    private static int minZ(int range) {
        return range >>> 6 & 7;
    }

    private static int maxZ(int range) {
        return range >>> 9 & 7;
    }

    private static int minY(int range) {
        return range >>> 12 & 3;
    }

    private static int maxY(int range) {
        return range >>> 14 & 3;
    }

    private static int cellCount(int range) {
        return (maxX(range) - minX(range) + 1) * (maxZ(range) - minZ(range) + 1) * (maxY(range) - minY(range) + 1);
    }
}
