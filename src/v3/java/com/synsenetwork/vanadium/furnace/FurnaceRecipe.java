package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.HeldStack;

/**
 * What becomes of one ingredient, copied from vanilla's recipe. Any thread.
 *
 * @param result      of one ingredient
 * @param cookingTime in ticks, at a speed of 1
 * @param maxOutput   how many results fit into the output slot
 * @param fillsBucket whether the ingredient is a wet sponge, which fills an empty bucket in the fuel slot
 */
record FurnaceRecipe(HeldStack result, int cookingTime, int maxOutput, boolean fillsBucket) {
    /** As vanilla's {@code getTotalCookTime}, with its rounding. In ticks. */
    int cookTotal(float speed) {
        return speed > 0.0F ? (int) Math.ceil(this.cookingTime / speed) : this.cookingTime;
    }
}
