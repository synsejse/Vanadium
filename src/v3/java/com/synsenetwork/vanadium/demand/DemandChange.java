package com.synsenetwork.vanadium.demand;

/**
 * The answer to a {@link DemandRequest}. Nobody changes the arrays any more.
 *
 * @param view         the chunks that the source wants loaded
 * @param spawn        those where mobs can spawn because of it
 * @param closeSpawn   those of them that are near enough for it wherever in its chunk the player is
 * @param loadingOrder packed positions in the target that may still need a ticket, the nearest first
 */
record DemandChange(DemandRequest request, SquareChange view, SquareChange spawn, SquareChange closeSpawn,
                    long[] loadingOrder) {
}
