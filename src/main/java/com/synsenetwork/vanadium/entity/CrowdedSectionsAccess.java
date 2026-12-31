package com.synsenetwork.vanadium.entity;

import java.util.function.LongSupplier;

/** An entity section storage's {@link CrowdedSections}. */
public interface CrowdedSectionsAccess {
    /** Server thread, after the level's ticks; see {@link CrowdedSections#refresh}. */
    void vanadium$refreshCrowds(LongSupplier unprotectedWrites);

    /** Instead of a refresh while sections aren't to be indexed; see {@link CrowdedSections#clear}. */
    void vanadium$clearCrowds();
}
