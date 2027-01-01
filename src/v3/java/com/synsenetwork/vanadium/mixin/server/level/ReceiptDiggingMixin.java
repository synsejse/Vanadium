package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.action.DiggingAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Tells whether vanilla would take the end of a dig as it is. Handled before its tick, one that comes a little early
 * could miss the tick of progress that it has in vanilla, and the block would come back for a moment.
 */
@Mixin(ServerPlayerGameMode.class)
public abstract class ReceiptDiggingMixin implements DiggingAccess {
    @Shadow
    protected ServerLevel level;

    @Shadow
    @Final
    protected ServerPlayer player;

    @Shadow
    private int destroyProgressStart;

    @Shadow
    private BlockPos destroyPos;

    @Shadow
    private int gameTicks;

    /** As in the STOP_DESTROY_BLOCK branch of {@code handleBlockBreakAction}, which decides in the end. */
    @Override
    public boolean vanadium$canFinish(BlockPos pos) {
        if (!pos.equals(this.destroyPos)) {
            return false;
        }
        BlockState state = this.level.getBlockState(pos);
        int ticks = this.gameTicks - this.destroyProgressStart + 1;
        return !state.isAir() && state.getDestroyProgress(this.player, this.level, pos) * ticks >= 0.7F;
    }
}
