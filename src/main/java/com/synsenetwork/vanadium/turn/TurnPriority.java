package com.synsenetwork.vanadium.turn;

/**
 * Kinds of owners, which share a worker's time. None goes before all others: each gets its share while it has work, and
 * time that one doesn't use is not saved up.
 */
public enum TurnPriority {
    /** Connections: what players send and are sent. */
    SESSION(1),
    /** Players, projectiles and what carries them. */
    PLAYER(1),
    /** The rest of the simulation. */
    ORDINARY(2),
    /** Long work that can wait, such as searches and generation. It never takes more than its part of the workers. */
    BACKGROUND(4);

    /** What a nanosecond costs: twice as much is half the share. */
    final int cost;

    TurnPriority(int cost) {
        this.cost = cost;
    }
}
