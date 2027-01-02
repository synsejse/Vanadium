package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.synsenetwork.vanadium.clone.CloneRequests;
import com.synsenetwork.vanadium.clone.CloneRequestsAccess;
import com.synsenetwork.vanadium.commands.DirectEdits;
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
 * Gives the server's {@link DirectEdits}, its large fills and clones, the time between two ticks that vanilla would
 * sleep. Players' actions and vanilla's tasks go first.
 */
@Mixin(MinecraftServer.class)
public abstract class FillVisitsMixin extends ReentrantBlockableEventLoop<TickTask>
        implements FillRequestsAccess, CloneRequestsAccess {
    @Shadow
    private boolean waitingForNextTick;

    @Unique
    private DirectEdits vanadium$directEdits;

    @Unique
    private FillRequests vanadium$fillRequests;

    @Unique
    private CloneRequests vanadium$cloneRequests;

    private FillVisitsMixin(String name, boolean propagatesCrashes) {
        super(name, propagatesCrashes);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createDirectEdits(CallbackInfo ci) {
        this.vanadium$directEdits = new DirectEdits();
        this.vanadium$fillRequests = new FillRequests(this.vanadium$directEdits);
        this.vanadium$cloneRequests = new CloneRequests(this.vanadium$directEdits);
    }

    @Override
    public CloneRequests vanadium$cloneRequests() {
        return this.vanadium$cloneRequests;
    }

    @Override
    public FillRequests vanadium$fillRequests() {
        return this.vanadium$fillRequests;
    }

    /** A server that is behind or sprints never gets to the other visits. */
    @Inject(method = "waitUntilNextTick", at = @At("HEAD"))
    private void vanadium$visitOnce(CallbackInfo ci) {
        this.vanadium$directEdits.runNext();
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
        return this.vanadium$directEdits.runNext();
    }

    @Inject(method = "onServerCrash", at = @At("HEAD"))
    private void vanadium$abandonEdits(CrashReport report, CallbackInfo ci) {
        this.vanadium$directEdits.abandon();
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void vanadium$finishEdits(CallbackInfo ci) {
        this.vanadium$directEdits.close();
    }
}
