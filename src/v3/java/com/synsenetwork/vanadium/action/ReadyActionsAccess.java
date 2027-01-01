package com.synsenetwork.vanadium.action;

/** A Minecraft server's {@link ReadyActions}, which it has from its constructor on. Any thread. */
public interface ReadyActionsAccess {
    ReadyActions vanadium$readyActions();
}
