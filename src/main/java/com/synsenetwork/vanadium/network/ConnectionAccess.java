package com.synsenetwork.vanadium.network;

import org.jetbrains.annotations.Nullable;

/** Implemented by {@code Connection}. */
public interface ConnectionAccess {
    /** What this connection sends goes here while its outbound protocol is play; null in every other protocol. */
    @Nullable
    Outbox vanadium$outbox();
}
