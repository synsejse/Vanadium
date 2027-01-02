package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.menu.SlotChange;

import java.util.List;

/**
 * A selected offer, or one trade. It holds for exactly these slots and terms.
 *
 * @param before  what the player had
 * @param offer   its index
 * @param terms   the offer's, before the trade
 * @param changes what happens to the slots, in this order. A slot can change more than once. Without what a trade takes
 *                from the payment, which vanilla's result slot does itself
 */
record TradeStep(TradeTable before, int offer, TradeOffer terms, List<SlotChange> changes) {
}
