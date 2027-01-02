package com.synsenetwork.vanadium.orb;

import net.minecraft.world.entity.player.Player;
import org.jspecify.annotations.Nullable;

/** What {@link OrbTurns} needs of an experience orb that vanilla keeps to itself. Server thread. */
public interface OrbAccess {
    /** In ticks. */
    int vanadium$age();

    /** In ticks. */
    void vanadium$setAge(int age);

    /** The player that attracts the orb, or null. May have left the level since. */
    @Nullable Player vanadium$followedPlayer();

    void vanadium$follow(@Nullable Player player);

    /** Has the orb take in others like it around it, as its own tick does now and then. */
    void vanadium$scanForMerges();
}
