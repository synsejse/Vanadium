package com.synsenetwork.vanadium.playerfile;

/** Minecraft's user cache, which is created before the server that it belongs to. */
public interface UserCacheAccess {
    /** Hands all later saves to the server's files. Called once, by the thread that creates the server. */
    void vanadium$saveTo(PlayerFiles files);
}
