package com.synsenetwork.vanadium.projectile;

/**
 * The flying arrows of one level since it started, in ticks of an arrow.
 *
 * @param handedOver those that used the path that a turn had traced
 * @param repeated   those in which Minecraft traced the path itself: the arrow or the terrain had changed since, or the
 *                   turn had met missing terrain or a block whose shape only Minecraft knows
 * @param held       those in which an arrow stood still because its turn wasn't done
 */
public record FlightProgress(long handedOver, long repeated, long held) {
}
