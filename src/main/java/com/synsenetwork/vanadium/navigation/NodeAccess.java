package com.synsenetwork.vanadium.navigation;

import net.minecraft.world.level.pathfinder.Node;

/** Resets a pooled {@link Node} to a fresh coordinate and hash. */
public interface NodeAccess {
    void vanadium$reset(int x, int y, int z, int hash);
}
