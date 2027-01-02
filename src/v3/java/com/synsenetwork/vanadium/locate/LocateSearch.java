package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import org.jspecify.annotations.Nullable;

/** What one {@code /locate} searches with. The server thread asks it now and then, and never waits for it. */
interface LocateSearch extends AutoCloseable {
    /**
     * Does what the server thread has to do for it, for a short while.
     *
     * @return whether the search is over
     */
    boolean advance();

    /** Once it is over: the place and what is there, or null if there is none within Minecraft's radius. */
    @Nullable Pair<BlockPos, ? extends Holder<?>> found();

    /** Ends the search, whether it is over or not. Calling it again does nothing. */
    @Override
    void close();
}
