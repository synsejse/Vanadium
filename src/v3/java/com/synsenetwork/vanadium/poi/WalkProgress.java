package com.synsenetwork.vanadium.poi;

/**
 * The searches for villagers' walks in one level since it started.
 *
 * @param pending     those that run or have an answer that the villager hasn't taken yet
 * @param found       those whose way a villager has begun to walk
 * @param refused     those whose way couldn't be followed any more when the answer came
 * @param dropped     those whose villager died, left, wanted to go elsewhere or got no answer in time
 * @param interrupted ways that were blocked while a villager walked them
 */
public record WalkProgress(int pending, long found, long refused, long dropped, long interrupted) {
}
