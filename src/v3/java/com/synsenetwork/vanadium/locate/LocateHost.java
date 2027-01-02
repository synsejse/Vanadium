package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import org.jspecify.annotations.Nullable;

/** The sender and the level of one {@code /locate}, apart so that it can be tested without them. Server thread. */
interface LocateHost {
    /** Whether the sender is a player who has left since. Nobody hears of the result then. */
    boolean hasLeft();

    /** Why an answer would be about a world or registries that are gone, or null. */
    @Nullable String staleReason();

    void reportFound(Pair<BlockPos, ? extends Holder<?>> found);

    void reportMissing();

    /** After an exception, which is in the log. */
    void reportFailed();

    void reportCancelled(String reason);
}
