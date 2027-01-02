package com.synsenetwork.vanadium.commands;

/** A Minecraft server's {@link DirectCommand}, which it has from its constructor on. */
public interface DirectCommandAccess {
    DirectCommand vanadium$directCommand();
}
