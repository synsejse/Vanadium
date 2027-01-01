package com.synsenetwork.vanadium.combat;

/** What the target's last hit leaves of a new one. */
enum Impact {
    /** The target is dead, or was just hit at least as hard. */
    NONE,

    /** It was just hit less hard: only the difference counts, and it isn't thrown back by the hit itself. */
    DIFFERENCE,

    FULL
}
