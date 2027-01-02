package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.publication.Slot;

/**
 * One player's open menu of one merchant, with a slot for each of the two. Vanilla lets a merchant trade with one
 * player at a time, so nobody else has a request in them. The host's, except what is final.
 *
 * <p>A session that went wrong is replaced by another one in slots of its own. So a turn that is late finds nothing in
 * this one and can't change what came after it.
 */
final class TradeSession {
    /** The live menu. Only compared. */
    final Object menu;
    final Slot<TradeTable> table;
    final Slot<MerchantStock> stock;

    /** What is published went another way than the live menu, or that has closed. */
    boolean broken;

    TradeSession(Object menu, Slot<TradeTable> table, Slot<MerchantStock> stock) {
        this.menu = menu;
        this.table = table;
        this.stock = stock;
    }
}
