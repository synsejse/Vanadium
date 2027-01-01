package com.synsenetwork.vanadium.interest;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;

import java.util.Set;

/** Vanilla's {@code ChunkMap.TrackedEntity}, whose class is private. Server thread. */
public interface TrackedEntityAccess {
    Entity vanadium$entity();

    /** How far the entity is shown without its passengers, before the server's scaling. In blocks. */
    int vanadium$range();

    /** The connections whose clients have the entity. Only vanilla changes it. */
    Set<ServerPlayerConnection> vanadium$seenBy();

    /** Vanilla's test of one pair, and what follows from it. */
    void vanadium$updatePlayer(ServerPlayer player);

    /** Has the player's client remove the entity, if it has it. */
    void vanadium$removePlayer(ServerPlayer player);

    /** After the entity has changed its section, which makes vanilla test all players in its next tick. */
    void vanadium$noteSectionChange();
}
