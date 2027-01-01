package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Mobs join a team when they are summoned, converted or loaded. Every tick looks teams up without a lock, so that
 * waits.
 */
@Mixin(ServerScoreboard.class)
public abstract class ServerScoreboardMixin extends Scoreboard {
    @WrapMethod(method = "addPlayerToTeam")
    private boolean vanadium$joinAfterWave(String player, PlayerTeam team, Operation<Boolean> original) {
        if (!CurrentWave.isInWave()) {
            return original.call(player, team);
        }

        CurrentWave.runAfterParallelWave(() -> original.call(player, team));
        return true;
    }

    @WrapMethod(method = "removePlayerFromTeam(Ljava/lang/String;Lnet/minecraft/world/scores/PlayerTeam;)V")
    private void vanadium$leaveAfterWave(String player, PlayerTeam team, Operation<Void> original) {
        if (!CurrentWave.isInWave()) {
            original.call(player, team);
            return;
        }

        CurrentWave.runAfterParallelWave(() -> {
            if (this.getPlayersTeam(player) == team) {
                original.call(player, team);
            }
        });
    }
}
