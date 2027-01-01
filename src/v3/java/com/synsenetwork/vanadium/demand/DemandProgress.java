package com.synsenetwork.vanadium.demand;

/**
 * Plans and tickets of one level since it started.
 *
 * @param plannedByTurns plans that turns have made
 * @param plannedByHost  those that the server thread made itself, because the pool had no room or was closed
 * @param installed      plans that the level's counts got
 * @param refused        those thrown away because the players or the view distance had changed meanwhile
 * @param ticketsAdded   chunks that began to load for players
 * @param ticketsRemoved those of them that no player was near any more
 */
public record DemandProgress(long plannedByTurns, long plannedByHost, long installed, long refused, long ticketsAdded,
                             long ticketsRemoved) {
}
