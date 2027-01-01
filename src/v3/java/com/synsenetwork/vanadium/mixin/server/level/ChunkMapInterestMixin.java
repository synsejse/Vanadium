package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.interest.ChunkInterest;
import com.synsenetwork.vanadium.interest.ChunkInterestAccess;
import com.synsenetwork.vanadium.interest.TrackedEntityAccess;
import com.synsenetwork.vanadium.tracking.TrackingRounds;
import com.synsenetwork.vanadium.tracking.TrackingRoundsAccess;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Vanilla tests every tracked entity of the level whenever a player moves, joins or leaves, which can be several times
 * a tick for each of them. The level's {@link ChunkInterest} does it for those entities where it can matter. Each
 * update stays where vanilla has it, so nobody sees an entity later than before. In each tick vanilla also visits every
 * tracked entity for changes, and the {@link TrackingRounds} leave out those that have none.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapInterestMixin implements ChunkInterestAccess, TrackingRoundsAccess {
    @Unique
    private ChunkInterest vanadium$interest;

    @Unique
    private TrackingRounds vanadium$rounds;

    @Shadow
    protected abstract int getPlayerViewDistance(ServerPlayer player);

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createInterest(CallbackInfo ci) {
        this.vanadium$interest = new ChunkInterest((ChunkMap) (Object) this);
        this.vanadium$rounds = new TrackingRounds();
    }

    @Override
    public ChunkInterest vanadium$interest() {
        return this.vanadium$interest;
    }

    @Override
    public TrackingRounds vanadium$rounds() {
        return this.vanadium$rounds;
    }

    @Override
    public int vanadium$viewDistance(ServerPlayer player) {
        return this.getPlayerViewDistance(player);
    }

    @WrapOperation(method = "addEntity", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;put(ILjava/lang/Object;)Ljava/lang/Object;"))
    private @Nullable Object vanadium$addInterest(Int2ObjectMap<Object> trackers, int id, Object tracker,
                                                  Operation<@Nullable Object> original) {
        Object before = original.call(trackers, id, tracker);
        this.vanadium$interest.add((TrackedEntityAccess) tracker);
        return before;
    }

    @WrapOperation(method = "removeEntity", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;remove(I)Ljava/lang/Object;"))
    private @Nullable Object vanadium$removeInterest(Int2ObjectMap<Object> trackers, int id,
                                                     Operation<@Nullable Object> original) {
        Object tracker = original.call(trackers, id);
        if (tracker != null) {
            this.vanadium$interest.remove((TrackedEntityAccess) tracker);
        }
        return tracker;
    }

    /** Vanilla's loop goes on with the player's own tracker, which everybody else sees. */
    @WrapOperation(method = "move", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()"
                    + "Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<Object> vanadium$updateMoved(Int2ObjectMap<Object> trackers,
                                                          Operation<ObjectCollection<Object>> original,
                                                          @Local(argsOnly = true) ServerPlayer player) {
        this.vanadium$interest.update(player);
        Object own = trackers.get(player.getId());
        return own == null ? ObjectLists.emptyList() : ObjectLists.singleton(own);
    }

    /** The first loop of the tick, for changes to send. */
    @WrapOperation(method = "tick()V", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()"
                    + "Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<Object> vanadium$leaveOutUnchanged(Int2ObjectMap<Object> trackers,
                                                                Operation<ObjectCollection<Object>> original) {
        return this.vanadium$rounds.changed(original.call(trackers));
    }

    /** The second loop of the tick, for those who have changed their section. */
    @WrapOperation(method = "tick()V", at = @At(value = "INVOKE", ordinal = 1,
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()"
                    + "Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<Object> vanadium$updateMovedPlayers(Int2ObjectMap<Object> trackers,
                                                                 Operation<ObjectCollection<Object>> original,
                                                                 @Local(ordinal = 0) List<ServerPlayer> movedPlayers) {
        for (ServerPlayer player : movedPlayers) {
            this.vanadium$interest.update(player);
        }
        return ObjectLists.emptyList();
    }

    /** Vanilla only gets here for a player. */
    @WrapOperation(method = "addEntity", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()"
                    + "Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<Object> vanadium$updateAdded(Int2ObjectMap<Object> trackers,
                                                          Operation<ObjectCollection<Object>> original,
                                                          @Local(argsOnly = true) Entity player) {
        this.vanadium$interest.update((ServerPlayer) player);
        return ObjectLists.emptyList();
    }

    /** Vanilla only gets here for a player. */
    @WrapOperation(method = "removeEntity", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()"
                    + "Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<Object> vanadium$forgetRemoved(Int2ObjectMap<Object> trackers,
                                                            Operation<ObjectCollection<Object>> original,
                                                            @Local(argsOnly = true) Entity player) {
        this.vanadium$interest.forget((ServerPlayer) player);
        return ObjectLists.emptyList();
    }
}
