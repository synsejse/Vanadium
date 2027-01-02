package com.synsenetwork.vanadium.trade;

import org.jspecify.annotations.Nullable;

/** The live menu and merchant of one request. An interface so that tests need no world. Server thread. */
interface TradeHost {
    /**
     * What the player has now.
     *
     * @param published what this is compared with, and returned if nothing is different. Null if there is none
     */
    TradeTable table(@Nullable TradeTable published);

    /** What the merchant offers now. */
    MerchantStock stock();

    /**
     * Has vanilla handle the request. Called at most once.
     *
     * @param result what is used in place of vanilla's own work, as far as the menu and the merchant still are as it
     *               has them. Null if vanilla has to do all of it
     * @return whether all steps of the result were used
     */
    boolean land(@Nullable TradeResult result);
}
