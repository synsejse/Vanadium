package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Slots;
import org.jspecify.annotations.Nullable;

/**
 * A player picks a drop up. The slots it fills, what is left on the ground and the receipt change together or not at
 * all.
 */
public final class Pickup {
    private Pickup() {
    }

    /**
     * Adds the pickup to a plan, which can have other changes. Any worker. It depends on up to six slots and changes up
     * to three of them. After a retry the caller clears the plan, reads the bodies again and stages it again.
     *
     * @param touch null if the drop's body is absent, in an image that the plan requires
     */
    public static StagedPickup stage(Slots slots, Plan plan, PickupInput input, PickupPlayer player,
                                     @Nullable DropTouch touch, long gameTime) {
        // Before the lives: whoever asks again after a death still gets the answer.
        Image<PickupReceipts> receiptsImage = plan.require(slots.slot(
                PickupReceipts.key(input.inventory().dimension(), input.playerLife())));
        PickupReceipts receipts = plan.draft(receiptsImage);
        long lastSequence = receipts == null ? 0 : receipts.lastSequence();
        if (receipts != null && input.sequence() <= lastSequence) {
            return new StagedPickup(StagedPickup.State.REPEATED, receipts.find(input.sequence()));
        }

        Image<PlayerInventory> inventoryImage = plan.require(slots.slot(input.inventory()));
        if (Lives.current(plan, inventoryImage, input.inventoryLife()) == null
                || Lives.current(plan, player.body(), input.playerLife()) == null
                || Lives.current(plan, player.route(), input.routeLife()) == null) {
            return new StagedPickup(StagedPickup.State.STALE, null);
        }
        if (input.sequence() != lastSequence + 1) {
            return new StagedPickup(StagedPickup.State.EARLY, null);
        }

        PickupReceipt receipt = take(slots, plan, input, player, touch, gameTime, inventoryImage);
        if (receipts == null) {
            plan.create(receiptsImage, PickupReceipts.first(receipt));
        } else {
            plan.update(receiptsImage, receipts.with(receipt));
        }
        return new StagedPickup(StagedPickup.State.STAGED, receipt);
    }

    /** @param inventoryImage present in the plan */
    private static PickupReceipt take(Slots slots, Plan plan, PickupInput input, PickupPlayer player,
                                      @Nullable DropTouch touch, long gameTime, Image<PlayerInventory> inventoryImage) {
        Image<DroppedStack> dropImage = plan.require(slots.slot(input.drop()));
        DroppedStack drop = Lives.current(plan, dropImage, input.dropLife());
        if (drop == null) {
            return new PickupReceipt(input.sequence(), PickupReceipt.Result.GONE, null);
        }
        if (!player.canPickUp() || !drop.isFor(player.id(), gameTime) || touch == null || !touch.touches(plan)) {
            return new PickupReceipt(input.sequence(), PickupReceipt.Result.NOT_ALLOWED, null);
        }

        HeldStack stack = drop.stack();
        PlayerInventory inventory = plan.draft(inventoryImage);
        SlotFill fill = inventory.insert(stack);
        if (fill.moved() > 0) {
            plan.update(inventoryImage, inventory.withSlots(fill.slots()));
        }

        HeldStack rest = fill.rest();
        if (rest == null || player.infiniteMaterials()) {
            plan.retire(dropImage);
            return new PickupReceipt(input.sequence(), PickupReceipt.Result.TAKEN, stack);
        }
        if (fill.moved() == 0) {
            return new PickupReceipt(input.sequence(), PickupReceipt.Result.NO_ROOM, null);
        }

        plan.update(dropImage, drop.withStack(rest));
        return new PickupReceipt(input.sequence(), PickupReceipt.Result.PARTLY_TAKEN, stack.withCount(fill.moved()));
    }
}
