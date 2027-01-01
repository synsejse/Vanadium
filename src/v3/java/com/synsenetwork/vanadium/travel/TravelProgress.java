package com.synsenetwork.vanadium.travel;

/**
 * The journeys through the Nether portals of one level since it started.
 *
 * @param waiting  those that haven't ended, with those of players who may still step out of the portal
 * @param departed those whose traveller was handed to Minecraft's teleport
 * @param built    how many of them needed a new portal on the other side
 * @param dropped  those whose traveller died, left or went out of the portal before, or had to begin again
 * @param refused  those for which the other side could not be loaded, or had no place
 */
public record TravelProgress(int waiting, long departed, long built, long dropped, long refused) {
}
