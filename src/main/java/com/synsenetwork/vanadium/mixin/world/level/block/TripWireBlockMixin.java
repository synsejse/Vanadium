package com.synsenetwork.vanadium.mixin.world.level.block;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.ArrivalSearches;
import com.synsenetwork.vanadium.tick.NotLoadedException;
import com.synsenetwork.vanadium.tick.TickAttempt;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.TripWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * A wire that is stepped on tells its hook, up to 41 blocks away, before it plans when to look again whether somebody
 * still stands there. If the way to the hook is not loaded, only the hook waits: a wire whose tick ended here would
 * stay pressed for good.
 */
@Mixin(TripWireBlock.class)
public abstract class TripWireBlockMixin {
    @WrapMethod(method = "updateSource")
    private void vanadium$waitForWay(Level level, BlockPos pos, BlockState state, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && Vanadium.config().enabled && level instanceof ServerLevel) {
            vanadium$tellHook(vanadium.arrivals(), () -> original.call(level, pos, state));
        } else {
            original.call(level, pos, state);
        }
    }

    @Unique
    private static void vanadium$tellHook(ArrivalSearches arrivals, Runnable tell) {
        NotLoadedException missing = TickAttempt.run(Runnable::run, tell);
        if (missing != null) {
            arrivals.whenLoaded(missing, () -> vanadium$tellHook(arrivals, tell));
        }
    }
}
