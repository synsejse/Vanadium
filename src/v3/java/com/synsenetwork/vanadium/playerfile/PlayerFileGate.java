package com.synsenetwork.vanadium.playerfile;

import java.io.IOException;
import java.nio.file.Path;

/** Called before every write of a player's file or the user cache. Only tests have one that waits or fails. */
@FunctionalInterface
public interface PlayerFileGate {
    PlayerFileGate OPEN = _ -> {
    };

    /**
     * On the thread that writes.
     *
     * @throws IOException to fail the write before it has touched the disk
     */
    void beforeWrite(Path file) throws IOException;
}
