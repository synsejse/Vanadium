package com.synsenetwork.vanadium.structure;

/**
 * Vanilla's entry for one kind of piece of a stronghold or a fortress: how likely it is, and how many of it a start
 * has. Vanilla has one entry per kind for all starts of the server. Here they are only what a start copies for itself.
 */
public interface PieceWeightAccess {
    /** A new entry of the same kind, with none placed. Any thread. */
    PieceWeightAccess vanadium$copy();

    int vanadium$weight();

    /** Whether the kind has a limit and hasn't reached it. */
    boolean vanadium$isBelowLimit();
}
