package com.synsenetwork.vanadium.mixin.server.commands;

import com.synsenetwork.vanadium.fill.FillModeAccess;
import com.synsenetwork.vanadium.fill.FillRequests;
import com.synsenetwork.vanadium.fill.FillRequestsAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.server.commands.FillCommand;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Predicate;

/** Vanilla changes the whole box while the tick waits. {@link FillRequests} takes what may be done in parts. */
@Mixin(FillCommand.class)
public abstract class FillCommandMixin {
    /**
     * Behind vanilla's checks of the size and the level, and before its first block. The 0 that it returns reaches
     * nobody: only a command without a result callback is taken.
     */
    @Inject(method = "fillBlocks", cancellable = true, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/core/BlockPos;betweenClosed(IIIIII)Ljava/lang/Iterable;"))
    private static void vanadium$fillInVisits(CommandSourceStack source, BoundingBox region, BlockInput target,
                                              @Coerce Object mode, @Nullable Predicate<BlockInWorld> predicate,
                                              boolean strict, CallbackInfoReturnable<Integer> cir) {
        FillRequests requests = ((FillRequestsAccess) source.getServer()).vanadium$fillRequests();
        if (requests.take(source, region, target, (FillModeAccess) mode, predicate, strict)) {
            cir.setReturnValue(0);
        }
    }
}
