package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.demand.PlayerDemand;
import com.synsenetwork.vanadium.demand.PlayerDemandAccess;
import it.unimi.dsi.fastutil.longs.LongIterator;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.TriState;
import net.minecraft.world.level.TicketStorage;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hands the players' positions to the level's {@link PlayerDemand}, instead of searching all chunks near them on the
 * server thread whenever one moves. Vanilla's two player trackers stay empty then, and so do their updates.
 */
@Mixin(DistanceManager.class)
public abstract class PlayerDemandMixin implements PlayerDemandAccess {
    @Shadow
    @Final
    private TicketStorage ticketStorage;

    @Unique
    private @Nullable PlayerDemand vanadium$demand;

    /** In chunks. The level sets it in its constructor, before it has a {@link PlayerDemand}. */
    @Unique
    private int vanadium$viewDistance;

    @Shadow
    protected abstract @Nullable ChunkHolder getChunk(long node);

    @Override
    public @Nullable PlayerDemand vanadium$demand() {
        return this.vanadium$demand;
    }

    @Override
    public void vanadium$setDemand(PlayerDemand demand) {
        this.vanadium$demand = demand;
    }

    @Override
    public int vanadium$viewDistance() {
        return this.vanadium$viewDistance;
    }

    @Override
    public TicketStorage vanadium$ticketStorage() {
        return this.ticketStorage;
    }

    @Override
    public @Nullable ChunkHolder vanadium$chunk(long chunk) {
        return this.getChunk(chunk);
    }

    @Inject(method = "addPlayer", at = @At("HEAD"))
    private void vanadium$addPlayer(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        if (this.vanadium$demand != null) {
            this.vanadium$demand.addPlayer(pos.x(), pos.z(), player);
        }
    }

    @Inject(method = "removePlayer", at = @At("HEAD"))
    private void vanadium$removePlayer(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        if (this.vanadium$demand != null) {
            this.vanadium$demand.removePlayer(pos.x(), pos.z(), player);
        }
    }

    /** The tracker's class is private. What vanilla does for simulation in the same methods stays. */
    @WrapWithCondition(method = {"addPlayer", "removePlayer"}, require = 4, at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/server/level/"
                    + "DistanceManager$FixedPlayerDistanceChunkTracker;update(JIZ)V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/server/level/"
                    + "DistanceManager$PlayerTicketTracker;update(JIZ)V")
    })
    private boolean vanadium$leaveTrackersEmpty(@Coerce Object tracker, long chunk, int level, boolean onlyDecreased) {
        return this.vanadium$demand == null;
    }

    @Inject(method = "updatePlayerTickets", at = @At("HEAD"))
    private void vanadium$setViewDistance(int viewDistance, CallbackInfo ci) {
        this.vanadium$viewDistance = viewDistance;
        if (this.vanadium$demand != null) {
            this.vanadium$demand.setViewDistance(viewDistance);
        }
    }

    /** The tickets have to change before vanilla updates the levels. True makes the server come back without a wait. */
    @WrapMethod(method = "runAllUpdates")
    private boolean vanadium$pumpDemand(ChunkMap scheduler, Operation<Boolean> original) {
        PlayerDemand demand = this.vanadium$demand;
        if (demand == null) {
            return original.call(scheduler);
        }

        demand.pump();
        return original.call(scheduler) || demand.isUnfinished();
    }

    @WrapMethod(method = "getNaturalSpawnChunkCount")
    private int vanadium$countSpawnChunks(Operation<Integer> original) {
        PlayerDemand demand = this.vanadium$demand;
        return demand == null ? original.call() : demand.spawnChunkCount();
    }

    @WrapMethod(method = "hasPlayersNearby")
    private TriState vanadium$findPlayersNearby(long chunk, Operation<TriState> original) {
        PlayerDemand demand = this.vanadium$demand;
        return demand == null ? original.call(chunk) : demand.hasPlayersNearby(chunk);
    }

    @WrapMethod(method = "getSpawnCandidateChunks")
    private LongIterator vanadium$spawnChunks(Operation<LongIterator> original) {
        PlayerDemand demand = this.vanadium$demand;
        return demand == null ? original.call() : demand.spawnChunks();
    }
}
