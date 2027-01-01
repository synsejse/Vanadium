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

/**
 * Which published bodies of one level are in which cell. A body is in the one cell that has its position, and whoever
 * publishes a body, moves it to another cell or takes it away changes the cells in the same plan. So a body is in the
 * index exactly as long as it is in its slot, whichever life that is, and old plans on it fail as a whole.
 *
 * <p>Each cell has slots of its own, and only while somebody is in it or a plan is about to put somebody there. Looking
 * somewhere creates none. Every {@link #stage} is followed by {@link #forgetEmpty}, whatever became of the plan: the
 * last one that is done with an empty cell then leaves nothing of it. Any thread, each with its own plan.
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

    private final Slots slots;
    private final int dimension;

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
        if (after != null && !fits(after.traits().width(), after.traits().height())) {
            throw new IllegalArgumentException("too large for the cells: " + after.traits());
        }
        MobBody replaced = before.value();
        if (staysInCell(replaced, after)) {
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
     * Drops the slots of the cells that {@link #stage} was about if nobody is in them. Called with the same bodies once
     * the plan was published, has failed or was given up. Another plan that is about to enter such a cell fails and
     * begins again. A slot that somebody has claimed stays, and is theirs to drop.
     */
    void forgetEmpty(Image<MobBody> before, @Nullable MobBody after) {
        MobBody replaced = before.value();
        if (staysInCell(replaced, after)) {
            return;
        }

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
