package com.synsenetwork.vanadium.trade;

import java.util.List;

/**
 * What a turn has made of a request, for good. Nobody changes it.
 *
 * @param steps one for a selected offer, and one for each trade. Empty if there is nothing that the turn can do, which
 *              leaves the request to vanilla
 * @param table what the player has after them
 * @param stock what the merchant offers after them
 */
record TradeResult(List<TradeStep> steps, TradeTable table, MerchantStock stock) {
}
