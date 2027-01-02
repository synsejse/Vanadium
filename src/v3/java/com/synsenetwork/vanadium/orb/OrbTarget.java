package com.synsenetwork.vanadium.orb;

import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * A player as orbs see them. Spectators have none.
 *
 * @param position the player's feet, from which vanilla measures who is near
 * @param aim      where orbs fly to: half as high as the player's eyes
 * @param isAlive  a dead player keeps the orbs that follow already, and gets no others
 */
record OrbTarget(UUID player, Vec3 position, Vec3 aim, boolean isAlive) {
}
