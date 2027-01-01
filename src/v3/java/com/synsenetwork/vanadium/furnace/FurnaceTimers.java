package com.synsenetwork.vanadium.furnace;

/**
 * What a furnace counts, in ticks, with vanilla's meaning of each number.
 *
 * @param lit       how long the fire still burns; 0 if it is out
 * @param litTotal  how long it burns on the latest fuel, for the flame in the menu
 * @param cooked    how long the ingredient has cooked
 * @param cookTotal how long it has to
 * @param speed     what the latest fuel divides cooking times by
 */
public record FurnaceTimers(int lit, int litTotal, int cooked, int cookTotal, float speed) {
    /** Commands can write anything into a block entity. {@link FurnaceState} only knows what vanilla counts itself. */
    boolean isOrdinary() {
        return this.lit >= 0 && this.litTotal >= 0 && this.cooked >= 0 && this.cookTotal >= 0
                && !Float.isNaN(this.speed);
    }
}
