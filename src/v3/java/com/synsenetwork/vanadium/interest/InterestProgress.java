package com.synsenetwork.vanadium.interest;

/**
 * What the players' looks at the entities of one level came to since it started.
 *
 * @param looks how often a player's view was brought up to date, such as after a move
 * @param pairs the pairs of a player and an entity that vanilla would have tested for them
 * @param asked those of them that vanilla's own test still decided. The rest was known from their chunks
 */
public record InterestProgress(long looks, long pairs, long asked) {
}
