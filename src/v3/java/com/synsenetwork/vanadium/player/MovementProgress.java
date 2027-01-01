package com.synsenetwork.vanadium.player;

/**
 * How many moves of a session got how far since it started. Only moves that the player's turns could take part in are
 * counted from {@code applied} on. The numbers are read one after the other, so they needn't add up while the player
 * moves.
 *
 * @param received   moves that were given to the player's turns, also those that only turn the head
 * @param refused    moves that weren't, because too many were waiting. Vanilla handled them alone
 * @param solved     answers that turns gave, on a worker. A move has several if the player was put elsewhere meanwhile
 * @param left       moves that a turn left to vanilla, because of blocks nearby
 * @param applied    moves that the live player made as far as a turn had found, in place of vanilla's search for blocks
 * @param unanswered moves that vanilla handled alone, because there was no answer when it was their turn
 * @param stale      answers that weren't used, because the live player or the terrain had changed
 * @param obstructed answers that weren't used, because of another entity or the world border
 * @param corrected  moves after which the live player wasn't where they wanted to be: refused, or ignored while a
 *                   teleport waits for its confirmation
 */
public record MovementProgress(long received, long refused, long solved, long left, long applied, long unanswered,
                               long stale, long obstructed, long corrected) {
}
