package com.synsenetwork.vanadium.playerfile;

import com.synsenetwork.vanadium.VanadiumServer;
import org.jspecify.annotations.Nullable;

/** A Minecraft server's {@link PlayerFiles}. */
public interface PlayerFilesAccess {
    PlayerFiles vanadium$playerFiles();

    /**
     * The running server's, or null if Minecraft has to read and write by itself: while no server runs, and once its
     * files are closed. Any thread.
     */
    static @Nullable PlayerFiles current() {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            return null;
        }
        PlayerFiles files = ((PlayerFilesAccess) vanadium.server()).vanadium$playerFiles();
        return files.isClosed() ? null : files;
    }
}
