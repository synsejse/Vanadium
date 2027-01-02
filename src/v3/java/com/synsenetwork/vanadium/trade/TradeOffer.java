package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.inventory.HeldStack;
import net.minecraft.world.item.Item;
import org.jspecify.annotations.Nullable;

/**
 * One offer as the server thread has seen it. Nobody changes it.
 *
 * @param firstCount  the price with the demand and the player's reputation in it
 * @param second      null if the offer asks for one item only
 * @param secondCount 0 without a second item
 * @param uses        how often it was taken since the merchant has restocked
 */
record TradeOffer(Item first, int firstCount, @Nullable Item second, int secondCount, HeldStack result, int uses,
                  int maxUses) {
    boolean isOutOfStock() {
        return this.uses >= this.maxUses;
    }

    TradeOffer withUse() {
        return new TradeOffer(this.first, this.firstCount, this.second, this.secondCount, this.result, this.uses + 1,
                this.maxUses);
    }

    /** As {@code MerchantOffer.satisfiedBy}. Null stands for an empty slot. */
    boolean isSatisfiedBy(@Nullable HeldStack payment, @Nullable HeldStack secondPayment) {
        if (payment == null || payment.item().item() != this.first || payment.count() < this.firstCount) {
            return false;
        }
        if (this.second == null) {
            return secondPayment == null;
        }
        return secondPayment != null && secondPayment.item().item() == this.second
                && secondPayment.count() >= this.secondCount;
    }
}
