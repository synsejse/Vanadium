package com.synsenetwork.vanadium.vehicle;

import java.util.UUID;

/**
 * What the seats of a boat depend on about one rider.
 *
 * @param animal       whether it sits further forward, and across a full boat
 * @param turnsFreely  whether the boat leaves its rotation alone
 * @param sideYaw      how far it turns from the boat's heading when it sits across, in degrees
 * @param attachHeight how far above its feet it is attached, in blocks
 */
record Rider(UUID uuid, boolean animal, boolean turnsFreely, float sideYaw, double attachHeight) {
}
