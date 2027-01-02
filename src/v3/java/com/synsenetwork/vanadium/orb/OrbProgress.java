package com.synsenetwork.vanadium.orb;

/**
 * The experience orbs of one level that have had turns of their own since it started.
 *
 * @param adopted   how often an orb got turns
 * @param installed how often a live orb was given what a later turn has published
 * @param proven    how often a live orb's tick needed none of vanilla's searches
 * @param disturbed how often something else has changed a live orb, which ends its turns
 */
public record OrbProgress(long adopted, long installed, long proven, long disturbed) {
}
