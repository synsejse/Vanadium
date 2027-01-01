package com.synsenetwork.vanadium.travel;

import org.jspecify.annotations.Nullable;

/** Copies the blocks around an exit in short steps, so that a tick can end between two of them. Server thread. */
@FunctionalInterface
interface SiteCapture {
    /** Copies another part. Returns the whole once nothing is left, and null before; not to be called after that. */
    @Nullable SiteTerrain advance();
}
