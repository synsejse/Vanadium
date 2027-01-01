package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Which published items of one level are in which cell. Items that could be one stack share a cell, and others only if
 * their hashes collide. So a pile of many kinds costs no more than each kind for itself. Stacks that are more than half
 * full have cells of their own, which such a stack never looks at. In a pile that has settled nearly all are.
 *
 * <p>The host changes the cells in the plan that publishes, moves or takes away the item. Turns only look, and need not
 * depend on what they saw: who came too late to be seen looks around for itself.
 */
final class MergeCells {
    /** Each cell's items are spread over so many slots, because a change copies all that are in one. */
    static final int SHARDS = 4;

    /**
     * A cell is a cube of 2 blocks. What an item reaches is shorter along each axis, also with the largest items, so it
     * is in two cells at most, on either side of a border and of 0.
     */
    private static final int SIZE_BITS = 1;

    /** Of the upper half of a cell's key, from the lowest bit: shard, size, owner. The item's hash follows. */
    private static final int SHARD_BITS = 2;
    private static final long LARGE = 1L << SHARD_BITS;
    private static final long OWNER_MASK = 0xFFFF_FFFFL & -(LARGE << 1);

    private final Slots slots;
    private final int dimension;

    /** @param dimension the server's number for the level in the keys of its slots */
    MergeCells(Slots slots, int dimension) {
        this.slots = slots;
        this.dimension = dimension;
    }

    /**
     * Host. Makes the plan change the cells with the item, if it gets into another one.
     *
     * @param before what was published of it last, or null if nothing was
     * @param after  what the plan publishes, or null if it takes the item away
     */
    void stage(Plan plan, Slot<MergeItem> item, @Nullable MergeItem before, @Nullable MergeItem after) {
        SlotKey<MergeCell> left = before == null ? null : this.keyOf(item, before);
        SlotKey<MergeCell> entered = after == null ? null : this.keyOf(item, after);
        if (left != null && left.equals(entered)) {
            return;
        }

        if (left != null) {
            Image<MergeCell> image = plan.require(this.slots.slot(left));
            MergeCell members = plan.draft(image);
            if (members == null) {
                throw new IllegalStateException("nothing is in the cell of " + before);
            }
            MergeCell rest = members.without(item);
            if (rest == null) {
                plan.retire(image);
            } else {
                plan.update(image, rest);
            }
        }
        if (entered != null) {
            Image<MergeCell> image = plan.require(this.slots.slot(entered));
            MergeCell members = plan.draft(image);
            if (members == null) {
                plan.create(image, MergeCell.of(item));
            } else {
                plan.update(image, members.with(item));
            }
        }
    }

    /** Host. Drops the slot of the cell that the item was in if nothing else is there. */
    void forgetEmpty(Slot<MergeItem> item, MergeItem before) {
        // Keeps one with something in it.
        this.slots.forget(this.slots.slot(this.keyOf(item, before)));
    }

    /**
     * All items that the asking one might reach and take, itself and some others included. Each cell is read by itself,
     * so an item that the host moves meanwhile can be in two of them, or in none. Any thread.
     */
    List<MergeCell> around(MergeItem asker, MergeGate gate) {
        // An item is in the cell of the lowest corner of its box.
        AABB box = asker.box();
        int maxX = cell(box.maxX + MergeItem.REACH);
        int maxY = cell(box.maxY);
        int maxZ = cell(box.maxZ + MergeItem.REACH);
        long small = kindBits(asker);
        List<MergeCell> found = new ArrayList<>();
        for (int x = cell(box.minX - MergeItem.REACH - MergeItem.MAX_SIZE); x <= maxX; x++) {
            for (int y = cell(box.minY - MergeItem.MAX_SIZE); y <= maxY; y++) {
                for (int z = cell(box.minZ - MergeItem.REACH - MergeItem.MAX_SIZE); z <= maxZ; z++) {
                    long position = BlockPos.asLong(x, y, z);
                    this.addMembers(small, position, asker, gate, found);
                    if (!asker.isLarge()) {
                        this.addMembers(small | LARGE, position, asker, gate, found);
                    }
                }
            }
        }
        return found;
    }

    private void addMembers(long bits, long position, MergeItem asker, MergeGate gate, List<MergeCell> found) {
        for (int shard = 0; shard < SHARDS; shard++) {
            Slot<MergeCell> slot = this.slots.find(this.dimension, MergeCell.KIND, bits | shard, position);
            MergeCell members = slot == null ? null : slot.observe().value();
            if (members != null) {
                found.add(members);
                gate.sampled(asker.id());
            }
        }
    }

    private SlotKey<MergeCell> keyOf(Slot<MergeItem> slot, MergeItem item) {
        long shard = slot.key().low() & SHARDS - 1;
        long high = kindBits(item) | (item.isLarge() ? LARGE : 0) | shard;
        AABB box = item.box();
        return new SlotKey<>(this.dimension, MergeCell.KIND, high,
                BlockPos.asLong(cell(box.minX), cell(box.minY), cell(box.minZ)));
    }

    /** The same for all that could be one stack. */
    private static long kindBits(MergeItem item) {
        long owner = item.owner() == null ? 0 : item.owner().hashCode() & OWNER_MASK;
        return (long) item.stack().item().hashCode() << Integer.SIZE | owner;
    }

    /** Rounds down, also below 0. */
    private static int cell(double block) {
        return Mth.floor(block) >> SIZE_BITS;
    }
}
