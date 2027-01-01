package com.synsenetwork.vanadium.blast;

/** What {@link BlastTurns} needs of a primed TNT. Server thread. */
public interface PrimedTntAccess {
    /** Of the explosion, as a part of the TNT's height. Vanilla's. */
    double CENTER_HEIGHT = 0.0625;

    float vanadium$explosionPower();

    /** Whether it came through a portal, whose blocks its blast then spares. */
    boolean vanadium$usedPortal();

    /** Vanilla's explosion where the TNT is, which doesn't remove it. */
    void vanadium$explode();
}
