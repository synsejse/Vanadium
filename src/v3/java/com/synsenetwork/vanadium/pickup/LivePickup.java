package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.inventory.DropTouch;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.PickupReceipt;
import com.synsenetwork.vanadium.inventory.PlayerInventory;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * The vanilla objects of one touch. They belong to the server thread and stay the authority on what a player has and
 * what lies on the ground, so a transfer only reaches them while they are as it found them.
 *
 * @param connection the player's at the touch
 */
record LivePickup(ServerLevel level, ServerPlayer player, ServerGamePacketListenerImpl connection, ItemEntity entity)
        implements PickupProjection {

    /** Where the player picks items up, as {@code Player.aiStep} has it. */
    static AABB reachOf(ServerPlayer player) {
        Entity vehicle = player.getVehicle();
        return vehicle != null && !vehicle.isRemoved()
                ? DropTouch.reachOf(player.getBoundingBox(), vehicle.getBoundingBox())
                : DropTouch.reachOf(player.getBoundingBox());
    }

    static boolean canPickUp(ServerPlayer player) {
        return player.getHealth() > 0.0F && !player.isSpectator();
    }

    /** Whether the player holds exactly this, in the same slots and with the same one selected. */
    static boolean hasExactly(Inventory live, PlayerInventory expected) {
        if (live.getSelectedSlot() != expected.selected() || live.getContainerSize() != expected.slots().size()) {
            return false;
        }
        for (int i = 0; i < live.getContainerSize(); i++) {
            if (!isExactly(live.getItem(i), expected.slots().get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isExactly(ItemStack live, @Nullable HeldStack expected) {
        if (expected == null || live.isEmpty()) {
            return expected == null && live.isEmpty();
        }
        return live.getCount() == expected.count() && live.getItem() == expected.item().item()
                && live.getComponentsPatch().equals(expected.item().components());
    }

    /** Whether the two are still where they can touch, and the player may take the drop. */
    boolean isPossible() {
        if (this.player.isRemoved() || this.player.level() != this.level || this.player.connection != this.connection
                || this.entity.isRemoved() || this.entity.level() != this.level) {
            return false;
        }

        ItemEntityAccess drop = (ItemEntityAccess) this.entity;
        UUID target = drop.vanadium$target();
        return canPickUp(this.player) && drop.vanadium$pickupDelay() == 0
                && (target == null || target.equals(this.player.getUUID()))
                && reachOf(this.player).intersects(this.entity.getBoundingBox());
    }

    @Override
    public boolean project(PickupTransfer transfer) {
        if (!this.isPossible()
                || this.player.hasInfiniteMaterials() != transfer.body().infiniteMaterials()
                || !Objects.equals(((ItemEntityAccess) this.entity).vanadium$target(), transfer.drop().owner())
                || !isExactly(this.entity.getItem(), transfer.drop().stack())
                || !hasExactly(this.player.getInventory(), transfer.before())) {
            return false;
        }

        this.fillSlots(transfer);
        this.takeDrop(transfer.receipt());
        return true;
    }

    /** Touches only the slots that change, and keeps the stacks in them: menus and the item in use refer to those. */
    private void fillSlots(PickupTransfer transfer) {
        Inventory inventory = this.player.getInventory();
        for (int i = 0; i < transfer.after().slots().size(); i++) {
            HeldStack after = transfer.after().slots().get(i);
            if (after == null || after == transfer.before().slots().get(i)) {
                continue;
            }

            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                stack = after.toItemStack();
                inventory.setItem(i, stack);
            } else {
                stack.setCount(after.count());
            }
            stack.setPopTime(Inventory.POP_TIME_DURATION);
        }
    }

    /**
     * In the order of {@link ItemEntity#playerTouch}. Statistics and advancements can run commands, so by then neither
     * the drop nor the player can be counted twice. Clients play the sound when they hear of {@code take}.
     */
    private void takeDrop(PickupReceipt receipt) {
        ItemStack stack = this.entity.getItem();
        Item item = stack.getItem();
        int count = stack.getCount();
        int moved = Objects.requireNonNull(receipt.moved()).count();
        if (receipt.result() == PickupReceipt.Result.TAKEN) {
            stack.setCount(0);
            this.player.take(this.entity, moved);
            this.entity.discard();
            // Advancements look at the stack that was picked up.
            stack.setCount(count);
        } else {
            // Another object, or the clients would not be told of the new count.
            this.entity.setItem(stack.copyWithCount(count - moved));
            this.player.take(this.entity, moved);
        }

        this.player.awardStat(Stats.ITEM_PICKED_UP.get(item), moved);
        this.player.onItemPickup(this.entity);
    }
}
