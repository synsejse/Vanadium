package com.synsenetwork.vanadium.clone;

/** A Minecraft server's {@link CloneRequests}, which it has from its constructor on. Any thread. */
public interface CloneRequestsAccess {
    CloneRequests vanadium$cloneRequests();
}
