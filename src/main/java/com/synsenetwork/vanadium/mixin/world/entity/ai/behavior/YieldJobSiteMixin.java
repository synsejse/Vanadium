package com.synsenetwork.vanadium.mixin.world.entity.ai.behavior;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.YieldJobSite;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.function.Consumer;

/** A villager without a job gives the job site it is walking to up to a neighbour who has the profession for it. */
@Mixin(YieldJobSite.class)
public abstract class YieldJobSiteMixin {
    /**
     * The only place where one mob's tick uses another's navigation: the neighbour finds a path to the site. That
     * search sets the neighbour's target, so it waits for the neighbour's own tick.
     */
    @WrapMethod(method = "canReachPos")
    private static boolean vanadium$ownNeighbour(PathfinderMob nearbyVillager, BlockPos poiPos, PoiType type,
                                                 Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enter(nearbyVillager, Interactions.Write.OTHER);
        try {
            return original.call(nearbyVillager, poiPos, type);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }

    /**
     * The hand-over. By now the neighbour may have found a site, been given one by somebody else, or died. It would
     * forget one of two sites, whose workstation then stayed taken for good, so the giver keeps its own. A giver who
     * has died has none any more.
     */
    @WrapOperation(method = "lambda$create$2", at = @At(value = "INVOKE",
            target = "Ljava/util/Optional;ifPresent(Ljava/util/function/Consumer;)V"))
    private static void vanadium$giveOnlyIfStillWanted(Optional<Villager> neighbour, Consumer<Villager> give,
                                                       Operation<Void> original, @Local(argsOnly = true) Villager giver,
                                                       @Local BlockPos site) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (neighbour.isEmpty() || vanadium == null
                || !vanadium.interactions().enterPair(neighbour.get(), Interactions.Write.PAIR)) {
            original.call(neighbour, give);
            return;
        }

        try {
            Brain<Villager> brain = neighbour.get().getBrain();
            Optional<GlobalPos> jobSite = brain.getMemory(MemoryModuleType.JOB_SITE);
            boolean wanted = jobSite.isEmpty() || jobSite.get().pos().equals(site);
            if (wanted && giver.isAlive() && neighbour.get().isAlive()
                    && !brain.hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE)) {
                original.call(neighbour, give);
            }
        } finally {
            vanadium.interactions().exitPair();
        }
    }
}
