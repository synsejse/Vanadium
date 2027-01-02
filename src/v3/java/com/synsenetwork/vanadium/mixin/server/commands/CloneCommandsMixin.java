package com.synsenetwork.vanadium.mixin.server.commands;

import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.clone.CloneModeAccess;
import com.synsenetwork.vanadium.clone.CloneRequests;
import com.synsenetwork.vanadium.clone.CloneRequestsAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.commands.CloneCommands;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Predicate;

/**
 * Vanilla copies the whole box while the tick waits. {@link CloneRequests} takes what may be done in parts, and refuses
 * what may not while an earlier edit is in its way.
 */
@Mixin(CloneCommands.class)
public abstract class CloneCommandsMixin {
    /**
     * Behind vanilla's checks of the boxes, the size and the level, and before it reads the first block. The 0 that it
     * returns reaches nobody: only a command without a result callback is taken.
     */
    @Inject(method = "clone", cancellable = true, at = @At(value = "INVOKE", ordinal = 0,
            target = "Lcom/google/common/collect/Lists;newArrayList()Ljava/util/ArrayList;"))
    private static void vanadium$cloneInVisits(CommandSourceStack source, @Coerce Object start, @Coerce Object end,
                                               @Coerce Object target, Predicate<BlockInWorld> filter,
                                               @Coerce Object mode, boolean strict,
                                               CallbackInfoReturnable<Integer> cir,
                                               @Local(ordinal = 0) BoundingBox region,
                                               @Local(ordinal = 1) BoundingBox destination,
                                               @Local(ordinal = 0) ServerLevel from,
                                               @Local(ordinal = 1) ServerLevel to) {
        CloneRequests requests = ((CloneRequestsAccess) source.getServer()).vanadium$cloneRequests();
        boolean move = ((CloneModeAccess) mode).vanadium$isMove();
        if (requests.take(source, from, region, to, destination, filter, move, strict)) {
            cir.setReturnValue(0);
        }
    }
}
