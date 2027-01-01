package com.synsenetwork.vanadium.player;

/**
 * Where a player's turns say that moves are worked out, so that the server thread goes on with their connection before
 * the next tick. An interface so that tests of {@link PlayerMoves} need no connection.
 */
@FunctionalInterface
public interface ReadyMoves {
    /** For a connection that leaves all moves to the ticks. */
    ReadyMoves UNUSED = () -> {
    };

    /** Any thread. Doesn't wait. */
    void announce();
}
