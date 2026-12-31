package com.synsenetwork.vanadium.mixin.world.entity.npc.villager;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;

/** What villagers do with each other in the same tick: gossip, and asking for a golem. */
@Mixin(Villager.class)
public abstract class VillagerMixin {
    /**
     * Gossiping copies the other villager's reputation map and stamps both villagers, and two
     * villagers gossip to each other in the same tick. The exchange owns both, so the map is never copied while
     * its owner changes it and the second exchange sees the first one's timestamp.
     */
    @WrapMethod(method = "gossip")
    private void vanadium$gossip(ServerLevel level, Villager target, long time, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterPair(target, Interactions.Write.PAIR);
        try {
            original.call(level, target, time);
        } finally {
            if (scoped) {
                vanadium.interactions().exitPair();
            }
        }
    }

    /**
     * All who panic ask for a golem in the same tick, and only who gets one tells the others. So they ask one after the
     * other.
     */
    @WrapMethod(method = "spawnGolemIfNeeded")
    private void vanadium$askInTurn(ServerLevel level, long time, int villagersNeeded, Operation<Void> original) {
        Villager self = (Villager) (Object) this;
        CurrentWave.runAfterParallelWave(() -> {
            if (self.isAlive()) {
                original.call(level, time, villagersNeeded);
            }
        });
    }
}
