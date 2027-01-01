package com.synsenetwork.vanadium.poi;

/**
 * What a search has found. It was possible when the search looked at it, and has to be checked again before anything
 * follows from it. Nobody changes it.
 *
 * @param goal   index of the goal that it leads to, or gets nearest to if it reaches none
 * @param places packed block positions from where the villager was to the goal, one step from each to the next
 */
record FoundWay(int goal, long[] places) {
}
