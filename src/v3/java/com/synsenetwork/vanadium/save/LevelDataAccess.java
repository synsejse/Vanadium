package com.synsenetwork.vanadium.save;

import org.jspecify.annotations.Nullable;

/** The {@link LevelFile} of a world, which it has while a server runs it. */
public interface LevelDataAccess {
    /** Called once, by the server that gets the world. What came before has written the file by itself. */
    void vanadium$openLevelFile();

    /** Null if it takes no saves: before a server has the world, and once its close has begun. */
    @Nullable LevelFile vanadium$levelFile();

    /** Returns once what was saved is written, also if another thread closes the file. */
    void vanadium$closeLevelFile();
}
