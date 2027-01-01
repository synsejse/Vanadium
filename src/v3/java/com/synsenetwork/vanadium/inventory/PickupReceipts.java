package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import org.jspecify.annotations.Nullable;

/**
 * How far the pickup inputs of one life of a player are settled, and the latest answers. It outlives the player, so
 * that an input that comes again late still gets its answer. The host retires and forgets it once none can come.
 */
public final class PickupReceipts {
    public static final Kind<PickupReceipts> KIND = Kind.inMemory(203, "pickup receipts");

    /** How many answers are kept, which bounds how many inputs can be under way. */
    public static final int RETAINED = 16;

    private final long lastSequence;

    /** By sequence modulo {@link #RETAINED}. */
    private final @Nullable PickupReceipt[] latest;

    private PickupReceipts(long lastSequence, @Nullable PickupReceipt[] latest) {
        this.lastSequence = lastSequence;
        this.latest = latest;
    }

    static PickupReceipts first(PickupReceipt receipt) {
        return new PickupReceipts(0, new PickupReceipt[RETAINED]).with(receipt);
    }

    /** @param dimension the same as in the key of the player's {@link PlayerInventory} */
    public static SlotKey<PickupReceipts> key(int dimension, long playerLife) {
        return new SlotKey<>(dimension, KIND, playerLife);
    }

    /** The latest settled input; all before it are, too. */
    public long lastSequence() {
        return this.lastSequence;
    }

    /** The answer to a settled input, or null if it is older than those kept. */
    public @Nullable PickupReceipt find(long sequence) {
        PickupReceipt receipt = this.latest[(int) (sequence % RETAINED)];
        return receipt != null && receipt.sequence() == sequence ? receipt : null;
    }

    PickupReceipts with(PickupReceipt receipt) {
        PickupReceipt[] latest = this.latest.clone();
        latest[(int) (receipt.sequence() % RETAINED)] = receipt;
        return new PickupReceipts(receipt.sequence(), latest);
    }
}
