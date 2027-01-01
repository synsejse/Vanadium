package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.synsenetwork.vanadium.fill.FillRequests;
import com.synsenetwork.vanadium.fill.FillRequestsAccess;
import net.minecraft.CrashReport;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.util.thread.ReentrantBlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Gives the server's {@link FillRequests} the time between two ticks that vanilla would sleep. Players' actions and
 * vanilla's tasks go first.
 */
@Mixin(MinecraftServer.class)
public abstract class FillVisitsMixin extends ReentrantBlockableEventLoop<TickTask> implements FillRequestsAccess {
    @Shadow
    private boolean waitingForNextTick;

    @Unique
    private FillRequests vanadium$fillRequests;

    private FillVisitsMixin(String name, boolean propagatesCrashes) {
        super(name, propagatesCrashes);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createFillRequests(CallbackInfo ci) {
        this.vanadium$fillRequests = new FillRequests();
    }

    @Override
    public FillRequests vanadium$fillRequests() {
        return this.vanadium$fillRequests;
    }

    /** A server that is behind or sprints never gets to the other visits. */
    @Inject(method = "waitUntilNextTick", at = @At("HEAD"))
    private void vanadium$visitOnce(CallbackInfo ci) {
        this.vanadium$fillRequests.runNext();
    }

    /**
     * With true, the server thread looks at the time and for tasks again before it sleeps. Not within a task, such as a
     * {@code /reload} over RCON, which waits here for its own end.
     */
    @ModifyReturnValue(method = "pollTask", at = @At("RETURN"))
    private boolean vanadium$visitWhenIdle(boolean mayHaveMoreTasks) {
        if (mayHaveMoreTasks || !this.waitingForNextTick || this.runningTask()) {
            return mayHaveMoreTasks;
        }
        return this.vanadium$fillRequests.runNext();
    }

    @Inject(method = "onServerCrash", at = @At("HEAD"))
    private void vanadium$abandonFills(CrashReport report, CallbackInfo ci) {
        this.vanadium$fillRequests.abandon();
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void vanadium$finishFills(CallbackInfo ci) {
        this.vanadium$fillRequests.close();
    }
}
