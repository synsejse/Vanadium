package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.publication.Kind;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/** All offers of a merchant in their order, with the prices for the player who trades. Nobody changes them. */
record MerchantStock(List<TradeOffer> offers) {
    static final Kind<MerchantStock> KIND = Kind.inMemory(271, "merchant stock");

    /** In place of an index. */
    static final int NO_OFFER = -1;

    MerchantStock withUse(int offer) {
        List<TradeOffer> changed = new ArrayList<>(this.offers);
        changed.set(offer, changed.get(offer).withUse());
        return new MerchantStock(changed);
    }

    /**
     * The index of the offer whose result the payment gets, as {@code MerchantContainer.updateSellItem} finds it, or
     * {@link #NO_OFFER}. The two payments can be either way round.
     */
    int offerFor(TradeTable table) {
        HeldStack payment = table.get(TradeTable.FIRST_PAYMENT);
        HeldStack secondPayment = table.get(TradeTable.SECOND_PAYMENT);
        if (payment == null) {
            payment = secondPayment;
            secondPayment = null;
        }

        int offer = this.find(payment, secondPayment, table.selected());
        if (offer == NO_OFFER || this.offers.get(offer).isOutOfStock()) {
            offer = this.find(secondPayment, payment, table.selected());
        }
        return offer == NO_OFFER || this.offers.get(offer).isOutOfStock() ? NO_OFFER : offer;
    }

    /** As {@code MerchantOffers.getRecipeFor}. */
    private int find(@Nullable HeldStack payment, @Nullable HeldStack secondPayment, int selected) {
        if (selected > 0 && selected < this.offers.size()) {
            return this.offers.get(selected).isSatisfiedBy(payment, secondPayment) ? selected : NO_OFFER;
        }
        for (int i = 0; i < this.offers.size(); i++) {
            if (this.offers.get(i).isSatisfiedBy(payment, secondPayment)) {
                return i;
            }
        }
        return NO_OFFER;
    }
}
