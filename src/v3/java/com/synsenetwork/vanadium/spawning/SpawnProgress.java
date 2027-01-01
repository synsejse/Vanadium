package com.synsenetwork.vanadium.spawning;

/**
 * The natural spawning of monsters in one level.
 *
 * @param areas   that have a scout at this moment
 * @param permits monsters that the areas may still add from what they have been given
 * @param placed  monsters that were added since the level started, without their riders and mounts
 * @param refused starts with sites from which nothing came, because the live level didn't allow it
 */
public record SpawnProgress(int areas, int permits, long placed, long refused) {
}
