package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.concurrent.PerThreadRandomSource;
import com.synsenetwork.vanadium.stage.BlockEntityStage;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.RandomSupport;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Objects;

/**
 * Block changes as shared writes, block entities through their stage ({@link BlockEntityStage}), and random numbers per
 * thread.
 */
@Mixin(Level.class)
public abstract class LevelMixin {
    @Shadow
    @Final
    private Thread thread;

    @Shadow
    @Final
    protected List<TickingBlockEntity> blockEntityTickers;

    /** Server levels only: the level's BLOCK_ENTITY stage. Client levels keep vanilla's ticking. */
    @Unique
    private @Nullable BlockEntityStage vanadium$blockEntityStage;

    /** Every thread draws from its own stream; see {@link PerThreadRandomSource}. */
    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/RandomSource;create()Lnet/minecraft/util/RandomSource;"))
    private RandomSource vanadium$perThreadRandom() {
        return new PerThreadRandomSource(RandomSupport.generateUniqueSeed());
    }

    /** Block changes made by entity ticks are shared writes, one at a time. */
    @WrapMethod(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z")
    private boolean vanadium$setBlock(BlockPos pos, BlockState state, int flags, int limit,
                                      Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            return original.call(pos, state, flags, limit);
        }

        vanadium.arrivals().beforeChange();
        boolean scoped = vanadium.interactions().enterShared(Interactions.Write.BLOCK);
        try {
            return original.call(pos, state, flags, limit);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }

    /** The block's drops are spawned before it is removed: a second entity breaking it must find it gone. */
    @WrapMethod(method = "destroyBlock")
    private boolean vanadium$destroyBlock(BlockPos pos, boolean dropResources, Entity breaker, int limit,
                                          Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            return original.call(pos, dropResources, breaker, limit);
        }

        vanadium.arrivals().beforeChange();
        boolean scoped = vanadium.interactions().enterShared(Interactions.Write.BLOCK);
        try {
            return original.call(pos, dropResources, breaker, limit);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        if ((Object) this instanceof ServerLevel level) {
            VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(),
                    "a level needs a running server");
            this.vanadium$blockEntityStage = new BlockEntityStage(
                    level, this.blockEntityTickers, vanadium.frame(), vanadium.scheduler());
        }
    }

    @Inject(method = "addBlockEntityTicker", at = @At("HEAD"), cancellable = true)
    private void vanadium$addBlockEntityTicker(TickingBlockEntity ticker, CallbackInfo ci) {
        BlockEntityStage stage = this.vanadium$blockEntityStage;
        if (stage != null) {
            stage.add(ticker);
            ci.cancel();
        }
    }

    @Inject(method = "tickBlockEntities", at = @At("HEAD"))
    private void vanadium$beginBlockEntityTicks(CallbackInfo ci) {
        BlockEntityStage stage = this.vanadium$blockEntityStage;
        if (stage != null) {
            stage.begin();
        }
    }

    @Redirect(method = "tickBlockEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/entity/TickingBlockEntity;tick()V"))
    private void vanadium$tickBlockEntity(TickingBlockEntity ticker) {
        BlockEntityStage stage = this.vanadium$blockEntityStage;
        if (stage == null) {
            ticker.tick();
            return;
        }

        stage.tick(ticker);
    }

    @Redirect(method = "getBlockEntity", at = @At(value = "INVOKE",
            target = "Ljava/lang/Thread;currentThread()Ljava/lang/Thread;"))
    private Thread vanadium$answerAnyThread() {
        return this.thread;
    }
}
