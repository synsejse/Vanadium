package com.synsenetwork.vanadium.fluid;

/**
 * Due ticks of water and lava in one level since it started.
 *
 * @param solvedByTurns      those that turns have solved; one that was solved again counts again
 * @param installedFromTurns those of them whose result the live blocks got, which may be that nothing changes
 * @param refused            results thrown away because a block that they depend on had changed
 * @param solvedByHost       those that Minecraft ran on the server thread: a turn can't tell what they do, or they had
 *                           been refused too often
 * @param handedBack         those that Minecraft got back as scheduled ticks, as their chunk went or stopped ticking
 */
public record FluidProgress(long solvedByTurns, long installedFromTurns, long refused, long solvedByHost,
                            long handedBack) {
}
