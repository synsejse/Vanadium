package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;

import java.util.UUID;

/**
 * The player of a {@link PickupInput}, as the images say that the turn has read.
 *
 * @param body              the image that the rest here and {@link DropTouch#reach} are from
 * @param route             what ties the player to a connection and a dimension; can be the same image
 * @param canPickUp         alive and no spectator
 * @param infiniteMaterials in creative mode, where what has no room vanishes, as in vanilla
 */
public record PickupPlayer(UUID id, Image<?> body, Image<?> route, boolean canPickUp, boolean infiniteMaterials) {
}
