package com.synsenetwork.vanadium.travel;

import org.jspecify.annotations.Nullable;

/** The configuration task of a login, which keeps its {@link LoginArea}. Server thread. */
public interface LoginAreaAccess {
    /** Once vanilla has found the place. */
    void vanadium$awaitArea(LoginArea area);

    /** Null until vanilla has found the place, and if Vanadium doesn't run. */
    @Nullable LoginArea vanadium$area();
}
