package com.synsenetwork.vanadium.fill;

/** A Minecraft server's {@link FillRequests}, which it has from its constructor on. Any thread. */
public interface FillRequestsAccess {
    FillRequests vanadium$fillRequests();
}
