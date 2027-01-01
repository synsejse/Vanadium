package com.synsenetwork.vanadium.travel;

/**
 * The journeys through the End portals of one level since it started, or through its End gateways.
 *
 * @param waiting  those that haven't ended, with those that try again after a failure
 * @param departed those whose traveller was handed to Minecraft's teleport
 * @param dropped  those whose traveller died, left the server or the portal before, or whose portal was removed
 * @param failed   how often the other side could not be loaded, or the search for a place there failed
 */
public record EndProgress(int waiting, long departed, long dropped, long failed) {
}
