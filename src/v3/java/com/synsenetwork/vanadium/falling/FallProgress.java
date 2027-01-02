package com.synsenetwork.vanadium.falling;

/**
 * The falling blocks of one level that have had turns of their own since it started.
 *
 * @param adopted    how often a block got turns
 * @param installed  how often a live block was given what a later turn has published
 * @param obstructed how often something was in the live block's way that its turns hadn't met
 * @param disturbed  how often something else has changed a live block
 */
public record FallProgress(long adopted, long installed, long obstructed, long disturbed) {
}
