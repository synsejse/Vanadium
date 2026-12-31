package com.synsenetwork.vanadium.entity;

import java.util.function.LongSupplier;

/** An entity section storage's {@link CrowdGrids}. */
public interface CrowdGridsAccess {
    /** Server thread, after the level's ticks; see {@link CrowdGrids#refresh}. */
    void vanadium$refreshCrowds(LongSupplier unprotectedWrites);

    /** Instead of a refresh while sections aren't to be indexed; see {@link CrowdGrids#clear}. */
    void vanadium$clearCrowds();
}
