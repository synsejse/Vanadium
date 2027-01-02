package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Which published bodies of one level are in which cell. A body is in the one cell that has its position, and whoever
 * publishes a body, moves it to another cell or takes it away changes the cells in the same plan. So a body is in the
 * index exactly as long as it is in its slot, whichever life that is, and old plans on it fail as a whole.
 *
 * <p>Each cell has slots of its own, and only while somebody is in it or a plan is about to put somebody there. Looking
 * somewhere creates none. Every {@link #stage} is followed by {@link #forgetEmpty}, whatever became of the plan: the
 * last one that is done with an empty cell then leaves nothing of it. Any thread, each with its own plan.
 *
 * <p>Both also count the crossing in the areas of its cells, before and after it can be published. Whoever finds none
 * under way and none begun after looking at several cells has seen them as they were at one moment.
 */
final class MobCells {
    /** Each cell's bodies are spread over so many slots, so that not all that enter or leave a crowd meet in one. */
    static final int SHARDS = 4;

    /**
     * The maximum width and height in blocks. Searches rely on these bounds even when a command changes a mob's scale.
     * A grown zombie is as high as this. Two such bodies together have to stay below the height of a cell.
     */
    static final float MAX_WIDTH = 1.0F;
    static final float MAX_HEIGHT = 1.95F;

    /** A cell is 2 blocks wide and 4 high: two bodies that touch are at most one cell apart on each axis. */
    private static final int WIDTH_BITS = 1;
    private static final int HEIGHT_BITS = 2;

    /**
     * Of a packed cell, from the lowest bit: y, z, x. Wide enough for all positions in a level; heights 16384 blocks
     * apart have the same cells.
     */
    private static final int PACKED_Y_BITS = 12;
    private static final int PACKED_XZ_BITS = 26;

    /** An area is so many cells wide, as a power of two, and as high as the level: 16 blocks, like a chunk. */
    static final int AREA_BITS = 3;
    /** A power of two. Areas that share their counts only make each other look twice. Chosen, not measured. */
    private static final int AREA_COUNTS = 256;
    /** Of the longs in {@link #crossings}: 128 bytes, so that crossings in two areas don't share a cache line. */
    private static final int AREA_STRIDE = 16;
    private static final int BEGUN = 0;
    private static final int FINISHED = 1;

    /** What {@link #settledCrossings} returns while a crossing is under way. */
    static final long UNDER_WAY = -1;

    private final Slots slots;
    private final int dimension;

    /** For each area how many crossings have {@link #BEGUN} and how many of these have {@link #FINISHED}. */
    private final AtomicLongArray crossings = new AtomicLongArray(AREA_COUNTS * AREA_STRIDE);

    /** @param dimension the server's number for the level's dimension */
    MobCells(Slots slots, int dimension) {
        this.slots = slots;
        this.dimension = dimension;
    }

    /** Whether a body of this size can be in the index. A mob that can't has no turns of its own. */
    static boolean fits(float width, float height) {
        return width <= MAX_WIDTH && height <= MAX_HEIGHT;
    }

    /**
     * Makes the plan change the cells with the body. It changes none if the body stays in its cell, and then doesn't
     * depend on any. The plan changes the body, too, which makes it fail if {@code before} is no longer current.
     *
     * @param before what the plan replaces, which may be absent
     * @param after  what the plan puts there, or null if it takes the body away
     * @throws IllegalArgumentException if the body is too large for the index
     */
    void stage(Plan plan, Image<MobBody> before, @Nullable MobBody after) {
        MobBody replaced = before.value();
        boolean stays = staysInCell(replaced, after);
        if (!stays) {
            // Before the check, because forgetEmpty also follows a failure and counts the same crossing as finished.
            this.count(BEGUN, replaced, after);
        }
        if (after != null && !fits(after.traits().width(), after.traits().height())) {
            throw new IllegalArgumentException("too large for the cells: " + after.traits());
        }
        if (stays) {
            return;
        }

        Slot<MobBody> body = before.slot();
        int shard = shardOf(body);
        if (replaced != null) {
            Slot<CellMembers> left = this.find(cellOf(replaced), shard);
            // Without it the body has left meanwhile, and the plan fails.
            if (left != null) {
                leave(plan, plan.require(left), body);
            }
        }
        if (after != null) {
            Image<CellMembers> entered = plan.require(
                    this.slots.slot(new SlotKey<>(this.dimension, CellMembers.KIND, shard, cellOf(after))));
            CellMembers members = plan.draft(entered);
            if (members == null) {
                plan.create(entered, CellMembers.of(body));
            } else {
                plan.update(entered, members.with(body));
            }
        }
    }

    private static void leave(Plan plan, Image<CellMembers> left, Slot<MobBody> body) {
        CellMembers members = plan.draft(left);
        if (members == null) {
            return;
        }

        CellMembers rest = members.without(body);
        if (rest == null) {
            plan.retire(left);
        } else if (rest != members) {
            plan.update(left, rest);
        }
    }

    /**
     * Drops the slots of the cells that {@link #stage} was about if nobody is in them. Called once per stage, with the
     * same bodies, when the plan was published, has failed or was given up. Another plan that is about to enter such a
     * cell fails and begins again. A slot that somebody has claimed stays, and is theirs to drop.
     */
    void forgetEmpty(Image<MobBody> before, @Nullable MobBody after) {
        MobBody replaced = before.value();
        if (staysInCell(replaced, after)) {
            return;
        }

        this.count(FINISHED, replaced, after);
        int shard = shardOf(before.slot());
        if (replaced != null) {
            this.forgetEmpty(cellOf(replaced), shard);
        }
        if (after != null) {
            this.forgetEmpty(cellOf(after), shard);
        }
    }

    private void forgetEmpty(long cell, int shard) {
        Slot<CellMembers> slot = this.find(cell, shard);
        if (slot != null) {
            this.slots.forget(slot);
        }
    }

    /** Counts a crossing once in each area that it leaves or enters. */
    private void count(int counter, @Nullable MobBody before, @Nullable MobBody after) {
        int left = before == null ? -1 : areaOf(before);
        int entered = after == null ? -1 : areaOf(after);
        if (left >= 0) {
            this.crossings.getAndIncrement(left + counter);
        }
        if (entered >= 0 && entered != left) {
            this.crossings.getAndIncrement(entered + counter);
        }
    }

    /**
     * How many crossings the area has had, or {@link #UNDER_WAY} if one isn't finished. If {@link #begunCrossings} is
     * still the same after looking at cells of the area, none of them has changed in between.
     */
    long settledCrossings(int area) {
        // In this order: the other way round, one that begins and finishes in between could hide another.
        long finished = this.crossings.get(area + FINISHED);
        long begun = this.crossings.get(area + BEGUN);
        return finished == begun ? begun : UNDER_WAY;
    }

    long begunCrossings(int area) {
        return this.crossings.get(area + BEGUN);
    }

    /** Some of the bodies in the cell, or null if none of these are there. Allocates nothing. */
    @Nullable CellMembers members(long cell, int shard) {
        Slot<CellMembers> slot = this.find(cell, shard);
        return slot == null ? null : slot.observe().value();
    }

    private @Nullable Slot<CellMembers> find(long cell, int shard) {
        return this.slots.find(this.dimension, CellMembers.KIND, shard, cell);
    }

    private static boolean staysInCell(@Nullable MobBody before, @Nullable MobBody after) {
        return before != null && after != null && cellOf(before) == cellOf(after);
    }

    static long cellOf(MobBody body) {
        Vec3 position = body.pose().position();
        return cellAt(cellXZ(position.x), cellY(position.y), cellXZ(position.z));
    }

    static long cellAt(int cellX, int cellY, int cellZ) {
        long mask = (1L << PACKED_XZ_BITS) - 1;
        return (cellX & mask) << PACKED_Y_BITS + PACKED_XZ_BITS | (cellZ & mask) << PACKED_Y_BITS
                | cellY & (1L << PACKED_Y_BITS) - 1;
    }

    private static int areaOf(MobBody body) {
        Vec3 position = body.pose().position();
        return areaAt(cellXZ(position.x) >> AREA_BITS, cellXZ(position.z) >> AREA_BITS);
    }

    /** Where an area has its counts. Its x and z are those of its cells without the lowest {@link #AREA_BITS}. */
    static int areaAt(int areaX, int areaZ) {
        long packed = (long) areaX << Integer.SIZE | Integer.toUnsignedLong(areaZ);
        return ((int) HashCommon.mix(packed) & AREA_COUNTS - 1) * AREA_STRIDE;
    }

    /** The cell's x or z of a position in blocks. */
    static int cellXZ(double block) {
        return Mth.floor(block) >> WIDTH_BITS;
    }

    /** The cell's y of a position in blocks. */
    static int cellY(double block) {
        return Mth.floor(block) >> HEIGHT_BITS;
    }

    /** The same one wherever the body goes. */
    private static int shardOf(Slot<MobBody> body) {
        return (int) HashCommon.murmurHash3(body.key().high() ^ body.key().low()) & SHARDS - 1;
    }
}
