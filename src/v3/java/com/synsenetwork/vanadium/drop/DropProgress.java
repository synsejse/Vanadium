package com.synsenetwork.vanadium.drop;

/**
 * The items of one level that have had turns of their own since it started.
 *
 * @param adopted   how often an item got turns
 * @param installed how often a live item was given what a later turn has published
 * @param proven    how often a live item's tick needed none of vanilla's searches
 * @param disturbed how often something else has changed a live item, which ends its turns
 */
public record DropProgress(long adopted, long installed, long proven, long disturbed) {
}
