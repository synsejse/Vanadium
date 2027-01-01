package com.synsenetwork.vanadium.streaming;

/**
 * Chunks of one level since it started.
 *
 * @param begun       copies that turns were given to encode
 * @param sent        packets with what a turn has encoded. More than were begun if players have shared them
 * @param refused     encoded chunks thrown away because their blocks or biomes had changed meanwhile
 * @param builtByHost packets that the server thread encoded itself: nobody had room for the turn, or the chunk had
 *                    been refused too often
 */
public record StreamingProgress(long begun, long sent, long refused, long builtByHost) {
}
