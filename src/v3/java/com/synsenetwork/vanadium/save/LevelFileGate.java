package com.synsenetwork.vanadium.save;

import java.io.IOException;

/** Called before every write of {@code level.dat} in the background. Only tests have one that waits or fails. */
@FunctionalInterface
public interface LevelFileGate {
    LevelFileGate OPEN = () -> {
    };

    /**
     * On the thread that writes.
     *
     * @throws IOException to fail the write before it has touched the disk
     */
    void beforeWrite() throws IOException;
}
