package com.synsenetwork.vanadium.chunk;

/** Duck interface on {@code SavedDataStorage} to invalidate a level's cached {@code WorldBorder} on writes. */
public interface WorldBorderCacheAccess {
    void vanadium$setWorldBorderInvalidator(Runnable invalidator);
}
