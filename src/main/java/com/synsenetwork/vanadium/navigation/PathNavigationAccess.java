package com.synsenetwork.vanadium.navigation;

/** Mixed into {@code PathNavigation}. */
public interface PathNavigationAccess {
    /** Has the path recomputed if a block changed near it since the last call; the mob's own tick calls this. */
    void vanadium$lookForBlockChanges();
}
