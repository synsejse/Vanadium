package com.synsenetwork.vanadium.chunk;

/** An entity, which may be on its way through a portal. */
public interface PortalTravelAccess {
    /**
     * Whether it has entered a portal whose other side is still loading. It does not tick until it arrives there, and
     * nothing hurts it, as if the server had waited.
     */
    boolean vanadium$isTravelling();

    /**
     * The tick in which it entered the portal is over: it waits where it is now. Some move on after they have entered.
     */
    void vanadium$waitHere();
}
