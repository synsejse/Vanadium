package com.synsenetwork.vanadium.structure;

/** The start piece of a stronghold, which has the choices of its attempt. */
public interface StrongholdStartAccess {
    /** Fails for a start that was loaded: its pieces are all there. */
    StrongholdChoices vanadium$choices();
}
