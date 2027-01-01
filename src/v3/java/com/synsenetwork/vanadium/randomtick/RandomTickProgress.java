package com.synsenetwork.vanadium.randomtick;

/**
 * The random ticks of one level.
 *
 * @param columns chunks that get random ticks at this moment
 * @param draws   of them, those for which a worker draws the next ticks
 * @param late    of them, those with ticks that are due and that the host hasn't got to yet
 * @param ticked  blocks and places for precipitation that the host has gone to since the level started
 * @param missed  game ticks that a chunk had to do without since then, as it had too many of them to catch up on
 */
public record RandomTickProgress(int columns, int draws, int late, long ticked, long missed) {
}
