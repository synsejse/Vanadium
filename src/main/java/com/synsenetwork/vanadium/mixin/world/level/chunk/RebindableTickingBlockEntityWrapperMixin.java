package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.stage.BlockEntityStage;
import com.synsenetwork.vanadium.stage.LevelCrash;
import com.synsenetwork.vanadium.tick.TickAttempt;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Is its own task in {@link BlockEntityStage}'s wave: a {@code ticker::tick} made every tick would allocate. */
@Mixin(LevelChunk.RebindableTickingBlockEntityWrapper.class)
public abstract class RebindableTickingBlockEntityWrapperMixin implements Runnable {
    @Shadow
    private TickingBlockEntity ticker;

    @Override
    public void run() {
        try {
            TickAttempt.tick(BlockEntityStage.TICK, this.ticker);
        } catch (Throwable failure) {
            throw LevelCrash.of(((LevelChunk.BoundTickingBlockEntity<?>) this.ticker).blockEntity.getLevel(), failure);
        }
    }
}
