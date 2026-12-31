package com.synsenetwork.vanadium.mixin.world.level.redstone;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.Arrivals;
import com.synsenetwork.vanadium.tick.Attempt;
import com.synsenetwork.vanadium.tick.CurrentWave;
import com.synsenetwork.vanadium.tick.NotThere;
import com.synsenetwork.vanadium.tick.TickThread;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

/**
 * Each thread runs its own neighbor-update cascade buffer instead of serializing the whole level on one
 * monitor. Vanilla clears {@code stack}, {@code addedThisLayer}, and {@code count} in {@code finally} at the
 * end of {@code runUpdates()}, so no state carries across cascades; parallel region stages isolate block
 * mutations spatially, and flat-wave {@code setBlock} calls serialize through {@code Interactions}.
 *
 * <p>No update waits for a chunk: one that reaches over the edge of what is loaded happens once that chunk has come,
 * while the rest of its cascade goes on.
 */
@Mixin(CollectingNeighborUpdater.class)
public abstract class CollectingNeighborUpdaterMixin {
    @Shadow
    @Final
    private Level level;

    @Shadow
    @Final
    private int maxChainedNeighborUpdates;

    @Shadow
    private @Nullable Consumer<BlockPos> debugListener;

    @Shadow
    private void addAndRun(BlockPos pos, CollectingNeighborUpdater.NeighborUpdates entry) {
        throw new AssertionError();
    }

    @Unique
    private Thread vanadium$ownerThread;

    @Unique
    private boolean vanadium$isDelegate;

    @Unique
    private volatile @Nullable Consumer<BlockPos> vanadium$sharedDebugListener;

    @Unique
    private volatile @Nullable ThreadLocal<CollectingNeighborUpdater> vanadium$delegates;

    /** Runs a step of an update and notes whether more follow; kept, as one made per update would allocate. */
    @Unique
    private Consumer<CollectingNeighborUpdater.NeighborUpdates> vanadium$runNext;

    @Unique
    private boolean vanadium$more;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$initialize(Level level, int maxChainedNeighborUpdates, CallbackInfo ci) {
        this.vanadium$ownerThread = Thread.currentThread();
        this.vanadium$runNext = updates -> this.vanadium$more = updates.runNext(this.level);
    }

    @WrapOperation(method = "runUpdates", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/redstone/CollectingNeighborUpdater$NeighborUpdates;runNext("
                    + "Lnet/minecraft/world/level/Level;)Z"))
    private boolean vanadium$runNextUpdate(CollectingNeighborUpdater.NeighborUpdates updates, Level level,
                                           Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !Vanadium.config().enabled || !(level instanceof ServerLevel server)) {
            return original.call(updates, level);
        }

        NotThere missing = Attempt.run(this.vanadium$runNext, updates);
        if (missing == null) {
            return this.vanadium$more;
        }

        vanadium$postpone(vanadium.arrivals(), server, updates, missing);
        return false;
    }

    /** On the server thread, so through the level's own updater: this one may be a worker's. */
    @Unique
    private static void vanadium$postpone(Arrivals arrivals, ServerLevel level,
                                          CollectingNeighborUpdater.NeighborUpdates updates, NotThere missing) {
        CollectingNeighborUpdaterMixin updater = (CollectingNeighborUpdaterMixin) (Object) level.neighborUpdater;
        CurrentWave.runAfterParallelWave(() -> arrivals.load(missing, failure -> {
            if (failure == null) {
                updater.addAndRun(BlockPos.ZERO, updates);
            }
        }));
    }

    @WrapMethod(method = "setDebugListener")
    private void vanadium$captureDebugListener(@Nullable Consumer<BlockPos> listener, Operation<Void> original) {
        this.vanadium$sharedDebugListener = listener;
        original.call(listener);
    }

    @WrapMethod(method = "addAndRun")
    private void vanadium$perThreadAddAndRun(BlockPos pos, CollectingNeighborUpdater.NeighborUpdates entry,
                                             Operation<Void> original) {
        if (this.vanadium$isDelegate) {
            original.call(pos, entry);
            return;
        }

        Thread current = Thread.currentThread();
        if (current == this.vanadium$ownerThread) {
            original.call(pos, entry);
            return;
        }

        CollectingNeighborUpdater delegate = this.vanadium$delegateFor(current);
        CollectingNeighborUpdaterMixin mixin = (CollectingNeighborUpdaterMixin) (Object) delegate;
        Consumer<BlockPos> listener = this.vanadium$sharedDebugListener;
        if (mixin.debugListener != listener) {
            delegate.setDebugListener(listener);
        }
        mixin.vanadium$invokeAddAndRun(pos, entry);
    }

    @Unique
    private void vanadium$invokeAddAndRun(BlockPos pos, CollectingNeighborUpdater.NeighborUpdates entry) {
        this.addAndRun(pos, entry);
    }

    @Unique
    private CollectingNeighborUpdater vanadium$delegateFor(Thread thread) {
        if (thread instanceof TickThread tickThread) {
            if (tickThread.neighborUpdaterOwner == this) {
                return (CollectingNeighborUpdater) tickThread.neighborUpdater;
            }

            CollectingNeighborUpdater delegate = this.vanadium$threadLocal().get();
            tickThread.neighborUpdaterOwner = this;
            tickThread.neighborUpdater = delegate;
            return delegate;
        }
        return this.vanadium$threadLocal().get();
    }

    @Unique
    private ThreadLocal<CollectingNeighborUpdater> vanadium$threadLocal() {
        ThreadLocal<CollectingNeighborUpdater> local = this.vanadium$delegates;
        if (local != null) {
            return local;
        }

        synchronized (this) {
            local = this.vanadium$delegates;
            if (local == null) {
                local = ThreadLocal.withInitial(this::vanadium$newDelegate);
                this.vanadium$delegates = local;
            }
            return local;
        }
    }

    @Unique
    private CollectingNeighborUpdater vanadium$newDelegate() {
        CollectingNeighborUpdater delegate = new CollectingNeighborUpdater(this.level, this.maxChainedNeighborUpdates);
        ((CollectingNeighborUpdaterMixin) (Object) delegate).vanadium$isDelegate = true;
        return delegate;
    }
}
