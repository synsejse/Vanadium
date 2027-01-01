package com.synsenetwork.vanadium.furnace;

/**
 * What the furnaces of a level have done since it started. Read one after the other, so they needn't belong together.
 *
 * @param smelted ingredients that turns have cooked and that are results in live furnaces
 * @param refused how often a live furnace didn't get what its turns had done, because somebody had taken what they
 *                used, the recipes were loaded again, or the furnace was gone
 */
public record FurnaceProgress(long smelted, long refused) {
}
