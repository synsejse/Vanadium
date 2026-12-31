package com.synsenetwork.vanadium.mixin.world.entity.animal.dolphin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.entity.animal.dolphin.Dolphin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Moves dolphin treasure searches off the entity wave so feeding a dolphin never triggers synchronous
 * chunk-status generation or stalls the server thread mid-wave.
 */
@Mixin(Dolphin.DolphinSwimToTreasureGoal.class)
public abstract class DolphinSwimToTreasureGoalMixin {
    /** In chunks, as in vanilla. */
    @Unique
    private static final int VANADIUM$SEARCH_RADIUS = 50;

    /** With less air left the dolphin gives up, as in vanilla. */
    @Unique
    private static final int VANADIUM$LEAST_AIR = 100;

    @Shadow
    @Final
    private Dolphin dolphin;

    @Shadow
    private boolean stuck;

    @Unique
    private volatile boolean vanadium$locating;

    @Unique
    private int vanadium$generation;

    @WrapMethod(method = "start")
    private void vanadium$startAsync(Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.asyncLocate().isEnabled()
                || !(this.dolphin.level() instanceof ServerLevel level)) {
            this.vanadium$locating = false;
            original.call();
            return;
        }

        this.stuck = false;
        this.dolphin.getNavigation().stop();
        // Clear any stale treasure position so tick() waits until the new async search finishes.
        this.dolphin.treasurePos = null;
        int generation = ++this.vanadium$generation;
        this.vanadium$locating = true;
        BlockPos origin = this.dolphin.blockPosition();
        vanadium.asyncLocate().locate(
                "dolphin treasure",
                () -> level.findNearestMapStructure(StructureTags.DOLPHIN_LOCATED, origin, VANADIUM$SEARCH_RADIUS,
                        false),
                found -> {
                    if (this.vanadium$generation != generation || !this.vanadium$locating) {
                        return;
                    }

                    this.vanadium$locating = false;
                    if (this.dolphin.isRemoved() || this.dolphin.level() != level) {
                        return;
                    }
                    if (found != null) {
                        this.dolphin.treasurePos = found;
                        level.broadcastEntityEvent(this.dolphin, EntityEvent.DOLPHIN_LOOKING_FOR_TREASURE);
                    } else {
                        this.stuck = true;
                    }
                });
    }

    @WrapMethod(method = "canContinueToUse")
    private boolean vanadium$continueWhileLocating(Operation<Boolean> original) {
        if (this.vanadium$locating) {
            return !this.stuck && this.dolphin.getAirSupply() >= VANADIUM$LEAST_AIR;
        }
        return original.call();
    }

    @WrapMethod(method = "stop")
    private void vanadium$stopWhileLocating(Operation<Void> original) {
        if (this.vanadium$locating) {
            this.vanadium$generation++;
            this.vanadium$locating = false;
            // Preserve gotFish when stopped solely to surface for air, matching vanilla.
            if (this.stuck) {
                this.dolphin.setGotFish(false);
            }
            return;
        }

        original.call();
    }
}
