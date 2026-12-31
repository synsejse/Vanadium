package com.synsenetwork.vanadium.mixin.world.scores;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.CurrentWave;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;
import java.util.function.Consumer;

/** Entity ticks change scores (statistics, health, kills) and forget those of what died, on any worker. */
@Mixin(Scoreboard.class)
public abstract class ScoreboardMixin {
    @Shadow
    @Final
    private Reference2ObjectMap<ObjectiveCriteria, List<Objective>> objectivesByCriteria;

    /** Several statistics per player and tick, of which most have no objective and take no lock. */
    @WrapMethod(method = "forAllObjectives")
    private void vanadium$scoreOneAtATime(ObjectiveCriteria criteria, ScoreHolder holder,
                                          Consumer<ScoreAccess> operation, Operation<Void> original) {
        if (!this.objectivesByCriteria.containsKey(criteria)) {
            return;
        }

        synchronized (this) {
            original.call(criteria, holder, operation);
        }
    }

    @WrapMethod(method = "getPlayerScoreInfo")
    private @Nullable ReadOnlyScoreInfo vanadium$readScore(ScoreHolder holder, Objective objective,
                                                           Operation<ReadOnlyScoreInfo> original) {
        synchronized (this) {
            return original.call(holder, objective);
        }
    }

    /** Leaves its team, which other ticks look up without a lock. */
    @WrapMethod(method = "entityRemoved")
    private void vanadium$forgetAfterWave(Entity entity, Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> original.call(entity));
    }
}
