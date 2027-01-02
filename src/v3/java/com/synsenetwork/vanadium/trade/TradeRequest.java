package com.synsenetwork.vanadium.trade;

/**
 * What a player asks of a merchant.
 *
 * @param offer the index of the selected offer, or {@link #NO_OFFER} for what is taken
 */
record TradeRequest(Kind kind, int offer) {
    private static final int NO_OFFER = -1;

    /** With the left or the right button: vanilla hands out the whole result either way. */
    static final TradeRequest TAKE = new TradeRequest(Kind.TAKE, NO_OFFER);

    /** With shift. */
    static final TradeRequest TAKE_ALL = new TradeRequest(Kind.TAKE_ALL, NO_OFFER);

    enum Kind {
        /** Puts what was paid back into the inventory, and as much as fits of what the offer asks for in its place. */
        SELECT,
        /** Trades once, onto the cursor. */
        TAKE,
        /** Trades into the inventory for as long as the payment, the stock and the room last. */
        TAKE_ALL
    }

    static TradeRequest select(int offer) {
        return new TradeRequest(Kind.SELECT, offer);
    }
}
