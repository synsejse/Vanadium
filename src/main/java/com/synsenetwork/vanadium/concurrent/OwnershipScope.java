package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/**
 * Open while an entity's tick writes to what isn't its own ({@link EntityOwnership}). The mixins where the game makes
 * such writes open one in a {@code try} with resources.
 *
 * <p>Each factory gives null, which {@code try} skips, where nobody else can interfere: without a server, on a thread
 * that ticks no entity, and in the cases named below. Whoever gets a scope may have waited for it, so what the write
 * depends on is checked again inside.
 */
public interface OwnershipScope extends AutoCloseable {
    /**
     * For a write to {@code target}: the thread owns the target's vehicle tree. Null for the ticking entity's own tree,
     * unless another scope has left that open to others, and for what its tick has created.
     */
    static @Nullable OwnershipScope enter(Entity target, EntityOwnership.Write write) {
        VanadiumServer vanadium = VanadiumServer.instance();
        return vanadium != null ? vanadium.ownership().enter(target, write) : null;
    }

    /**
     * For a write to what all entity ticks of the server share (blocks, explosions, listeners): such writes run one at
     * a time.
     */
    static @Nullable OwnershipScope enterShared(EntityOwnership.Write write) {
        VanadiumServer vanadium = VanadiumServer.instance();
        return vanadium != null ? vanadium.ownership().enterShared(write) : null;
    }

    /**
     * For an operation between the ticking entity and {@code other} that {@code other}'s tick may start in reverse in
     * the same instant (two items merging, two parents breeding, a mob taking an item that is merging): the thread owns
     * both trees. Null if both are one, and for what the tick has created.
     */
    static @Nullable OwnershipScope enterPair(Entity other, EntityOwnership.Write write) {
        VanadiumServer vanadium = VanadiumServer.instance();
        return vanadium != null ? vanadium.ownership().enterPair(other, write) : null;
    }

    @Override
    void close();
}
