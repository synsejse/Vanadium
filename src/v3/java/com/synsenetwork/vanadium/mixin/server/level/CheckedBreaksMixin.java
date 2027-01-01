package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.action.PredictedActions;
import com.synsenetwork.vanadium.action.PredictedActionsAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.BooleanSupplier;

/** Breaks the blocks that turns have checked, just before the level sends its changed blocks. */
@Mixin(ServerLevel.class)
public abstract class CheckedBreaksMixin {
    @Shadow
    public abstract List<ServerPlayer> players();

    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;tick(Ljava/util/function/BooleanSupplier;Z)V"))
    private void vanadium$settleBreaks(BooleanSupplier haveTime, CallbackInfo ci) {
        // A copy: a break can run commands, and those can move players.
        for (ServerPlayer player : List.copyOf(this.players())) {
            PredictedActions actions = ((PredictedActionsAccess) player.connection).vanadium$actions();
            if (actions != null) {
                actions.settleChecked();
            }
        }
    }
}
