package com.synsenetwork.vanadium.poi;

/** What a mob's navigation knows of a route that a detached search has found. Server thread. */
public interface WalkRouteAccess {
    /**
     * As if the navigation had searched for the route's path itself, which it has to follow already. Changed blocks
     * are noted at the route from now on for as long as it follows that path.
     */
    void vanadium$follow(WalkRoute route);
}
