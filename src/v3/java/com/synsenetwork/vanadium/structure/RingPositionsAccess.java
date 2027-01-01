package com.synsenetwork.vanadium.structure;

/** What the structure state of a level knows about its structures in rings. */
public interface RingPositionsAccess {
    /** Any thread, once the level has been created. */
    RingPositions vanadium$ringPositions();
}
