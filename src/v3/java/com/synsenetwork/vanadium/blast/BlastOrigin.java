package com.synsenetwork.vanadium.blast;

/**
 * Where a blast begins, in block coordinates, and what its rays draw their strength from. The same origin in the same
 * terrain has the same rays. Any thread.
 */
public record BlastOrigin(double x, double y, double z, long seed) {
}
