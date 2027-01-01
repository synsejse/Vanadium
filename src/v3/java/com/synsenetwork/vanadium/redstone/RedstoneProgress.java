package com.synsenetwork.vanadium.redstone;

/**
 * Circuits of one level since it started.
 *
 * @param solvedByTurns      those that turns have solved
 * @param installedFromTurns those of them whose power the live wires got
 * @param refused            those thrown away because something had changed meanwhile. Their wires were noted again
 * @param solvedByHost       those that the server thread solved itself: nobody had room for their turn, they had been
 *                           refused too often, or the level closed
 * @param waited             how often a wire had to wait for terrain that wasn't loaded
 * @param handedBack         wires that Minecraft updated when the level closed, because they still waited
 */
public record RedstoneProgress(long solvedByTurns, long installedFromTurns, long refused, long solvedByHost,
                               long waited, long handedBack) {
}
