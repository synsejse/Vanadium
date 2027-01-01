package com.synsenetwork.vanadium.vehicle;

/**
 * The boats of one level that have had turns of their own since it started.
 *
 * @param installed how often the live boat was given a later turn's pose
 * @param corrected how often it wasn't, because an entity had come into the way since
 * @param seated    how often a rider was given the seat that a turn had found
 */
public record VehicleProgress(long installed, long corrected, long seated) {
}
