package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.pickup.ItemEntityAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/** Vanilla's item entities of one level. They stay the truth on what lies on the ground, also for saves. */
record LiveItems(ServerLevel level, ItemIdentities identities) implements MergeHost<ItemEntity> {
    /** How far an item may be from where it was published, along each axis, in blocks. Chosen, not measured. */
    private static final double MAX_DRIFT = 0.25;

    @Override
    public @Nullable MergeItem capture(ItemEntity entity) {
        ItemStack stack = entity.getItem();
        if (!this.isMergable(entity) || stack.getCount() >= MergeItem.MAX_COUNT) {
            return null;
        }
        HeldStack held = this.identities.hold(stack);
        return held == null ? null : new MergeItem(entity.getUUID(), held,
                ((ItemEntityAccess) entity).vanadium$target(), entity.getBoundingBox(), false);
    }

    @Override
    public Object stackOf(ItemEntity entity) {
        return entity.getItem();
    }

    @Override
    public boolean isNear(ItemEntity entity, MergeItem captured) {
        AABB box = entity.getBoundingBox();
        AABB published = captured.box();
        return this.isMergable(entity) && entity.getItem().getCount() == captured.stack().count()
                && Math.abs(box.minX - published.minX) < MAX_DRIFT
                && Math.abs(box.minY - published.minY) < MAX_DRIFT
                && Math.abs(box.minZ - published.minZ) < MAX_DRIFT;
    }

    @Override
    public boolean isExactly(ItemEntity entity, MergeItem captured) {
        ItemStack stack = entity.getItem();
        HeldStack expected = captured.stack();
        return this.isMergable(entity) && stack.getCount() == expected.count()
                && stack.getItem() == expected.item().item()
                && stack.getComponentsPatch().equals(expected.item().components())
                && Objects.equals(((ItemEntityAccess) entity).vanadium$target(), captured.owner());
    }

    private boolean isMergable(ItemEntity entity) {
        return entity.level() == this.level && ((MergingItemAccess) entity).vanadium$isMergable();
    }

    @Override
    public boolean reaches(ItemEntity asker, ItemEntity other) {
        return MergeItem.reaches(asker.getBoundingBox(), other.getBoundingBox());
    }

    /** What hears of the last one that went can have taken either of them away. */
    @Override
    public void merge(ItemEntity survivor, ItemEntity absorbed) {
        if (!survivor.isRemoved() && !absorbed.isRemoved()) {
            ((MergingItemAccess) survivor).vanadium$absorb(absorbed);
        }
    }
}
