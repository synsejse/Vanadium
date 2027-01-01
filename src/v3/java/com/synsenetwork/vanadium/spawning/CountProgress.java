package com.synsenetwork.vanadium.spawning;

/**
 * How far the counts of one level are.
 *
 * @param revision of the newest finished count, or 0 before the first
 * @param paused   whether nothing spawned naturally in the last tick because there was no usable count
 */
public record CountProgress(long revision, boolean paused) {
}
