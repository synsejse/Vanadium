package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.world.phys.AABB;

import java.util.UUID;

/**
 * A player as a pickup sees them. Its life is that of the player in this level on this connection, so it stands for
 * the route, too: it ends when the player leaves the level, respawns or disconnects.
 *
 * @param reach     where the player picks items up, in block coordinates
 * @param canPickUp alive and no spectator
 */
record PickerBody(AABB reach, boolean canPickUp, boolean infiniteMaterials) {
    private static final Kind<PickerBody> KIND = Kind.inMemory(210, "picker body");

    static SlotKey<PickerBody> key(int dimension, UUID player) {
        return new SlotKey<>(dimension, KIND, player.getMostSignificantBits(), player.getLeastSignificantBits());
    }
}
