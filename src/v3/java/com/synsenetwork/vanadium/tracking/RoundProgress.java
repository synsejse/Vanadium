package com.synsenetwork.vanadium.tracking;

/**
 * What the rounds over the tracked entities of one level came to since it started.
 *
 * @param asked  how often a tracked entity had its turn in a round, each of which vanilla would have visited
 * @param passed how many of those had nothing to send and needed no visit
 */
public record RoundProgress(long asked, long passed) {
}
