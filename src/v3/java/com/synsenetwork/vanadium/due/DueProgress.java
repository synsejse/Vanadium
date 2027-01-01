package com.synsenetwork.vanadium.due;

/**
 * Scheduled ticks of one kind in one level since it started.
 *
 * @param orderedByTurns    those that turns have put in order
 * @param orderedLate       those that were handed to a turn, but that the server thread had to put in order itself
 *                          because they were due first
 * @param admitted          those that were due and taken out of their queue to run
 * @param admittedFromTurns those of {@code admitted} that ran in the order that a turn had made
 */
public record DueProgress(long orderedByTurns, long orderedLate, long admitted, long admittedFromTurns) {
}
