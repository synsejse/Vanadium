package com.synsenetwork.vanadium.clone;

/** A mode of {@code /clone}, whose own class is private. */
public interface CloneModeAccess {
    /** Whether it empties the source. */
    boolean vanadium$isMove();
}
