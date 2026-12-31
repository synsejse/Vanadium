package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.network.PlayerInput;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.network.PacketProcessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Runs the levels as one frame, tracks entities at the end of the tick, and uses the time between ticks for players'
 * input, urgent work and what was put off.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
    @Unique
    private static final long VANADIUM$LATE_TASKS_NANOS = 5_000_000L;

    /** Which dimension's chunk tasks are next. */
    @Unique
    private int vanadium$turn;

    /** One frame for all levels instead of vanilla's loop over them. */
    @WrapOperation(method = "tickChildren", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;"))
    private Iterable<ServerLevel> vanadium$runFrame(
            MinecraftServer server, Operation<Iterable<ServerLevel>> original, BooleanSupplier haveTime) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            return original.call(server);
        }
        if (!Vanadium.config().enabled) {
            vanadium.frame().stop();
            return original.call(server);
        }

        vanadium.frame().run(haveTime);
        return Collections.emptyList();
    }

    /** Every player's chunks have to be on their way before tracking spawns the entities in them. */
    @Redirect(method = "tickChildren", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;resumeFlushing()V"))
    private void vanadium$flushAfterTracking(ServerGamePacketListenerImpl connection) {
    }

    @Inject(method = "tickChildren", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/notifications/ServerActivityMonitor;tick()V"))
    private void vanadium$trackEntities(BooleanSupplier shouldKeepTicking, CallbackInfo ci) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.tracking().run();
        }
        for (ServerPlayer player : this.getPlayerList().getPlayers()) {
            player.connection.resumeFlushing();
        }
    }

    /** The loop around this condition is the server's own wait; a task that waits inside it handles no packets. */
    @ModifyArg(method = "waitUntilNextTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;managedBlock(Ljava/util/function/BooleanSupplier;)V"))
    private BooleanSupplier vanadium$handleInputMeanwhile(BooleanSupplier due) {
        if (!vanadium$inputOnArrival()) {
            return due;
        }

        MinecraftServer server = (MinecraftServer) (Object) this;
        return () -> {
            PlayerInput.handle(server);
            return due.getAsBoolean();
        };
    }

    /** What arrived during a tick that left no time to wait is answered before the next one, too. */
    @WrapOperation(method = "processPacketsAndTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"))
    private void vanadium$handleInput(PacketProcessor processor, Operation<Void> original) {
        if (vanadium$inputOnArrival()) {
            PlayerInput.handle((MinecraftServer) (Object) this);
        } else {
            PlayerInput.resumeWaiting();
            original.call(processor);
        }
    }

    @Unique
    private static boolean vanadium$inputOnArrival() {
        return Vanadium.config().enabled && Vanadium.config().inputOnArrival;
    }

    @Shadow
    public abstract PlayerList getPlayerList();

    @Shadow
    private boolean waitingForNextTick;

    @Shadow
    private long nextTickTimeNanos;

    @Shadow
    @Final
    private ServerTickRateManager tickRateManager;

    /** Players who join or travel share the time between two ticks with the chunk tasks. */
    @Inject(method = "pollTaskInternal", cancellable = true, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;"))
    private void vanadium$doUrgentWork(CallbackInfoReturnable<Boolean> cir) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (this.waitingForNextTick && vanadium != null && vanadium.spareTime().takeTurn()) {
            cir.setReturnValue(true);
        }
    }

    /**
     * The dimensions take turns. In vanilla's order the Nether and the End get nothing while the overworld has chunk
     * tasks.
     */
    @WrapOperation(method = "pollTaskInternal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;"))
    private Iterable<ServerLevel> vanadium$takeTurns(MinecraftServer server,
                                                     Operation<Iterable<ServerLevel>> original) {
        List<ServerLevel> levels = new ArrayList<>();
        original.call(server).forEach(levels::add);
        Collections.rotate(levels, this.vanadium$turn++);
        return levels;
    }

    @WrapOperation(method = "pollTaskInternal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;pollTask()Z"))
    private boolean vanadium$runChunkTask(ServerChunkCache chunks, Operation<Boolean> original) {
        long start = System.nanoTime();
        if (!original.call(chunks)) {
            return false;
        }

        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.spareTime().chunksWorked(System.nanoTime() - start);
        }
        return true;
    }

    /**
     * Nothing to do before the next tick: work that was put off gets a slice. Without any, in the last part of the wait
     * (armed by the tick that just ended), spin a short slice instead of parking. The surrounding managedBlock loop
     * keeps polling tasks between slices, so task processing during the wait is unchanged.
     */
    @Inject(method = "waitForTasks", at = @At("HEAD"), cancellable = true)
    private void vanadium$useTheWait(CallbackInfo ci) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (!this.waitingForNextTick || vanadium == null) {
            return;
        }

        long now = Util.getNanos();
        if (vanadium.spareTime().use(this.nextTickTimeNanos - now)
                || vanadium.serverSpin().spin(this.nextTickTimeNanos, now)) {
            ci.cancel();
        }
    }

    /**
     * Chunk tasks go on for a while when the next tick is already due, so that chunks load on a server without spare
     * time, too. Vanilla gives them another whole tick, which halves the tick rate for everyone while somebody
     * explores.
     */
    @ModifyArg(method = "runServer", at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(JJ)J"), index = 0)
    private long vanadium$limitLateTasks(long end) {
        if (!Vanadium.config().enabled || !Vanadium.config().carryOver) {
            return end;
        }
        return Math.min(end, Util.getNanos() + VANADIUM$LATE_TASKS_NANOS);
    }

    /**
     * Vanilla does not begin to wait before all tasks are done, and while chunks load there are always more: nobody
     * else would get a turn. The wait runs them as well. What it had no time for follows in
     * {@link #vanadium$endTheWait}.
     */
    @WrapOperation(method = "waitUntilNextTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;runAllTasks()V"))
    private void vanadium$beginTheWait(MinecraftServer server, Operation<Void> original) {
        if (!Vanadium.config().enabled || this.tickRateManager.isSprinting()) {
            original.call(server);
        }
    }

    /** By now the time is over, so this runs only the tasks that have waited for several ticks. */
    @Inject(method = "waitUntilNextTick", at = @At("RETURN"))
    private void vanadium$endTheWait(CallbackInfo ci) {
        if (Vanadium.config().enabled && !this.tickRateManager.isSprinting()) {
            ((MinecraftServer) (Object) this).runAllTasks();
        }

        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.spareTime().waitEnded();
        }
    }

    /** Vanilla saves every player, chunk and entity at once, which stops a full server for a tenth of a second. */
    @WrapOperation(method = "autoSave", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;saveEverything(ZZZ)Z"))
    private boolean vanadium$saveInSpareTime(MinecraftServer server, boolean silent, boolean flush, boolean force,
                                             Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !Vanadium.config().enabled) {
            return original.call(server, silent, flush, force);
        }

        vanadium.spareTime().setAutosaving(true);
        try {
            return original.call(server, silent, flush, force);
        } finally {
            vanadium.spareTime().setAutosaving(false);
        }
    }

    /** {@code /save-all flush} reports that everything is on the disk, and backups start from there. */
    @Inject(method = "saveEverything", at = @At("RETURN"))
    private void vanadium$flushPlayerFiles(boolean silent, boolean flush, boolean force,
                                           CallbackInfoReturnable<Boolean> cir) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (flush && vanadium != null) {
            vanadium.asyncPlayerIo().drain();
        }
    }

    /**
     * Wakes from the wait for the next tick when the spin window starts instead of when the tick is due, or for input.
     */
    @ModifyArg(method = "waitForTasks", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/locks/LockSupport;parkNanos(Ljava/lang/Object;J)V"), index = 1)
    private long vanadium$parkUntilSpin(long nanos) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (!this.waitingForNextTick || vanadium == null) {
            return nanos;
        }

        long untilSpin = vanadium.serverSpin().parkNanos(this.nextTickTimeNanos, nanos);
        return vanadium$inputOnArrival()
                ? PlayerInput.parkNanos((MinecraftServer) (Object) this, untilSpin) : untilSpin;
    }

    @Redirect(method = "reloadResources", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;isSameThread()Z"))
    private boolean vanadium$reloadWithoutWaiting(MinecraftServer minecraftServer) {
        return CurrentWave.isWorkerThread();
    }
}
