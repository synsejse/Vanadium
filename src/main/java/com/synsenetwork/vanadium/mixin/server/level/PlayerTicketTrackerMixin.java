package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.chunk.NearestPlayerDistances;
import com.synsenetwork.vanadium.chunk.NearestPlayerDistancesAccess;
import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Players' chunk tickets depend on whether a chunk is within the view distance, and the queue of those to load on how
 * far inside it is. Vanilla follows the distances up to 32 chunks, and so has thousands of them to update, and to tell
 * that queue about, whenever a player who is alone crosses a chunk border.
 */
@Mixin(DistanceManager.PlayerTicketTracker.class)
public abstract class PlayerTicketTrackerMixin implements NearestPlayerDistancesAccess {
    @Shadow
    private int viewDistance;

    @Shadow
    public abstract void runAllUpdates();

    /**
     * Vanilla compares each chunk's distance with the old and the new view distance, so it needs those within either.
     */
    @WrapMethod(method = "updateViewDistance")
    private void vanadium$updateViewDistance(int next, Operation<Void> original) {
        NearestPlayerDistances distances = this.vanadium$nearestPlayerDistances();
        distances.setRange(Math.max(next, this.viewDistance));
        // The queue has to know the new distances before their tickets follow.
        this.runAllUpdates();
        original.call(next);
        distances.setRange(this.viewDistance);
    }
}
