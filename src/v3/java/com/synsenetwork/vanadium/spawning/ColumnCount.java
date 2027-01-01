package com.synsenetwork.vanadium.spawning;

/**
 * The counted mobs of one chunk at some moment. Nobody changes the arrays.
 *
 * @param mobs    how many count for the caps of the players nearby, by the ordinal of their category
 * @param charges of those that have one
 */
record ColumnCount(int[] mobs, MobCharge[] charges) {
}
