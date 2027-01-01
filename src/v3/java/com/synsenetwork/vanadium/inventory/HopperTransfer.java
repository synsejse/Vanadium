package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;

/**
 * What a hopper moves: one item into or out of another container, or a drop into itself. Both sides and the cooldown
 * change together or not at all. Any worker.
 *
 * <p>The caller's plan requires the blocks that say that the hopper is enabled and where it faces. As in vanilla, a
 * turn can push and then pull or collect in one plan: the cooldown that counts is the one from before the plan.
 */
public final class HopperTransfer {
    /** Ticks from one transfer to the next. */
    public static final int COOLDOWN = 8;

    /**
     * Ticks until an empty hopper that another one filled moves the item on. Vanilla sets 7 or 8, depending on whether
     * it has ticked yet, and then counts to the same tick.
     */
    private static final int COOLDOWN_AFTER_RECEIVING = COOLDOWN - 1;

    /** What a method has put into the plan. */
    public enum Result {
        MOVED,
        /** The plan takes the whole drop. Then the caller retires its body in the same plan. */
        MOVED_WHOLE_DROP,
        /** Nothing there fits, or the drop is out of reach. The plan changes nothing. */
        NOTHING,
        /** It is not {@link ContainerInventory#transferAt} yet. The plan changes nothing. */
        COOLING_DOWN,
        /** A container or the drop is gone or has been replaced. The plan changes nothing. */
        STALE
    }

    private HopperTransfer() {
    }

    /** Moves one item out of the hopper. */
    public static Result push(Slots slots, Plan plan, ContainerFace hopper, ContainerFace destination, long gameTime) {
        return move(slots, plan, hopper, destination, hopper, gameTime);
    }

    /** Moves one item into the hopper. */
    public static Result pull(Slots slots, Plan plan, ContainerFace source, ContainerFace hopper, long gameTime) {
        return move(slots, plan, source, hopper, hopper, gameTime);
    }

    /**
     * Moves one item out of the hopper, where both containers are the same from each side. For a caller that has their
     * present images: the slots are not looked up again, where another container may be meanwhile.
     */
    public static Result push(Plan plan, Image<ContainerInventory> hopper, Image<ContainerInventory> destination,
                              long gameTime) {
        return move(plan, hopper, ContainerFace.whole(hopper), destination, ContainerFace.whole(destination), hopper,
                gameTime);
    }

    /** Moves one item into the hopper, otherwise like {@link #push(Plan, Image, Image, long)}. */
    public static Result pull(Plan plan, Image<ContainerInventory> source, Image<ContainerInventory> hopper,
                              long gameTime) {
        return move(plan, source, ContainerFace.whole(source), hopper, ContainerFace.whole(hopper), hopper, gameTime);
    }

    /** @param hopper the one of the two whose turn it is */
    private static Result move(Slots slots, Plan plan, ContainerFace from, ContainerFace to, ContainerFace hopper,
                               long gameTime) {
        Image<ContainerInventory> sourceImage = plan.require(slots.slot(from.key()));
        Image<ContainerInventory> destinationImage = plan.require(slots.slot(to.key()));
        return move(plan, sourceImage, from, destinationImage, to, hopper == from ? sourceImage : destinationImage,
                gameTime);
    }

    /** @param hopperImage the one of the two whose turn it is */
    private static Result move(Plan plan, Image<ContainerInventory> sourceImage, ContainerFace from,
                               Image<ContainerInventory> destinationImage, ContainerFace to,
                               Image<ContainerInventory> hopperImage, long gameTime) {
        if (from.key().equals(to.key())) {
            throw new IllegalArgumentException("a transfer from " + from.key() + " to itself");
        }

        ContainerInventory source = Lives.current(plan, sourceImage, from.life());
        ContainerInventory destination = Lives.current(plan, destinationImage, to.life());
        if (source == null || destination == null) {
            return Result.STALE;
        }
        if (isCoolingDown(hopperImage, gameTime)) {
            return Result.COOLING_DOWN;
        }

        for (int i = 0; i < from.size(); i++) {
            int slot = from.slot(i);
            HeldStack stack = source.slots().get(slot);
            if (stack == null) {
                continue;
            }
            SlotFill fill = fill(destination, to, stack.withCount(1));
            if (fill.moved() == 0) {
                continue;
            }

            HeldStack left = stack.count() == 1 ? null : stack.withCount(stack.count() - 1);
            long sourceTransferAt = hopperImage == sourceImage ? gameTime + COOLDOWN : source.transferAt();
            long destinationTransferAt = hopperImage == destinationImage ? gameTime + COOLDOWN
                    : afterReceiving(destination, gameTime);
            plan.update(sourceImage, new ContainerInventory(source.slots().with(slot, left), sourceTransferAt));
            plan.update(destinationImage, new ContainerInventory(fill.slots(), destinationTransferAt));
            return Result.MOVED;
        }
        return Result.NOTHING;
    }

    /**
     * Takes as much of a drop as fits. Players' pickup delay and owner don't count for a hopper. It cools down after
     * part of a drop, too, where vanilla may look at the next drop.
     */
    public static Result collect(Slots slots, Plan plan, ContainerFace hopper, SlotKey<DroppedStack> dropKey,
                                 long dropLife, DropTouch touch, long gameTime) {
        Image<ContainerInventory> hopperImage = plan.require(slots.slot(hopper.key()));
        Image<DroppedStack> dropImage = plan.require(slots.slot(dropKey));
        ContainerInventory inventory = Lives.current(plan, hopperImage, hopper.life());
        DroppedStack drop = Lives.current(plan, dropImage, dropLife);
        if (inventory == null || drop == null) {
            return Result.STALE;
        }
        if (isCoolingDown(hopperImage, gameTime)) {
            return Result.COOLING_DOWN;
        }
        if (!touch.touches(plan)) {
            return Result.NOTHING;
        }

        SlotFill fill = fill(inventory, hopper, drop.stack());
        if (fill.moved() == 0) {
            return Result.NOTHING;
        }

        plan.update(hopperImage, new ContainerInventory(fill.slots(), gameTime + COOLDOWN));
        HeldStack rest = fill.rest();
        if (rest == null) {
            plan.retire(dropImage);
            return Result.MOVED_WHOLE_DROP;
        }
        plan.update(dropImage, drop.withStack(rest));
        return Result.MOVED;
    }

    /** @param image present; its own value counts, not what the plan has made of it */
    private static boolean isCoolingDown(Image<ContainerInventory> image, long gameTime) {
        ContainerInventory hopper = image.value();
        if (!hopper.isHopper()) {
            throw new IllegalArgumentException("no hopper is at " + image.slot());
        }
        return gameTime < hopper.transferAt();
    }

    private static SlotFill fill(ContainerInventory inventory, ContainerFace face, HeldStack stack) {
        SlotFill fill = new SlotFill(inventory.slots(), stack);
        for (int i = 0; i < face.size(); i++) {
            fill.merge(face.slot(i));
            fill.place(face.slot(i));
        }
        return fill;
    }

    /** When a container can move items that another hopper's item went into. A longer cooldown than usual stays. */
    private static long afterReceiving(ContainerInventory inventory, long gameTime) {
        if (!inventory.isHopper() || !inventory.slots().isEmpty() || inventory.transferAt() - gameTime > COOLDOWN) {
            return inventory.transferAt();
        }
        return gameTime + COOLDOWN_AFTER_RECEIVING;
    }
}
