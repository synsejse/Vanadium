package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.publication.Kind;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * An item on the ground that has room for more, as the host last saw it. Never saved: the live one is the truth.
 *
 * @param id       of the entity, for reports and tests
 * @param owner    the only player who can take it, or null for anyone; vanilla's {@code target}
 * @param box      in block coordinates
 * @param reserved whether a published merge has it. Only the host changes the item then
 */
record MergeItem(UUID id, HeldStack stack, @Nullable UUID owner, AABB box, boolean reserved) {
    static final Kind<MergeItem> KIND = Kind.inMemory(230, "merging item");

    /** Vanilla's merge fills no stack beyond this, also where more would fit. */
    static final int MAX_COUNT = 64;

    /** How far from its own box an item looks for others along x and z, in blocks. Vanilla's. */
    static final double REACH = 0.5;

    /** In blocks, along each axis. {@link MergeCells} rely on it. Vanilla's items have 0.25. */
    static final double MAX_SIZE = 0.3;

    /** Whether the cells have place for an item of this size. */
    static boolean fits(AABB box) {
        return Math.max(box.getXsize(), Math.max(box.getYsize(), box.getZsize())) <= MAX_SIZE;
    }

    /** Whether vanilla's search around {@code from} finds {@code other}. */
    static boolean reaches(AABB from, AABB other) {
        return from.inflate(REACH, 0.0, REACH).intersects(other);
    }

    /** How many more it takes. */
    int room() {
        return Math.min(this.stack.item().maxCount(), MAX_COUNT) - this.stack.count();
    }

    /** More than half full: two such items never merge. */
    boolean isLarge() {
        return this.stack.count() > this.room();
    }

    /** Whether the two can be one stack, wherever they are. */
    boolean takes(MergeItem other) {
        return this.stack.item() == other.stack.item() && other.stack.count() <= this.room()
                && (this.owner == null ? other.owner == null : this.owner.equals(other.owner));
    }

    MergeItem reserve() {
        return new MergeItem(this.id, this.stack, this.owner, this.box, true);
    }
}
