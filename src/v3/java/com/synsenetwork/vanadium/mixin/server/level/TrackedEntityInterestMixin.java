package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.interest.ChunkInterest;
import com.synsenetwork.vanadium.interest.InterestMember;
import com.synsenetwork.vanadium.interest.InterestedEntityAccess;
import com.synsenetwork.vanadium.interest.TrackedEntityAccess;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * Tells the level's {@link ChunkInterest} which clients get and remove the entity. Vanilla also collects all passengers
 * for each test to find the entity's range, which only changes with them.
 */
@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
public abstract class TrackedEntityInterestMixin implements TrackedEntityAccess {
    @Shadow
    @Final
    private Entity entity;

    @Shadow
    @Final
    private int range;

    @Shadow
    @Final
    private Set<ServerPlayerConnection> seenBy;

    @Shadow
    public abstract void updatePlayer(ServerPlayer player);

    @Shadow
    public abstract void removePlayer(ServerPlayer player);

    @Shadow
    protected abstract int scaledRange(int range);

    @Override
    public Entity vanadium$entity() {
        return this.entity;
    }

    @Override
    public int vanadium$range() {
        return this.range;
    }

    @Override
    public Set<ServerPlayerConnection> vanadium$seenBy() {
        return this.seenBy;
    }

    @Override
    public void vanadium$updatePlayer(ServerPlayer player) {
        this.updatePlayer(player);
    }

    @Override
    public void vanadium$removePlayer(ServerPlayer player) {
        this.removePlayer(player);
    }

    /** Null before and after the level tracks the entity with this tracker. */
    @Unique
    private @Nullable InterestMember vanadium$member() {
        InterestMember member = ((InterestedEntityAccess) this.entity).vanadium$interest();
        return member != null && member.tracker() == this ? member : null;
    }

    /** Before the client is sent the entity, as mods may hear of that and look at others. */
    @ModifyExpressionValue(method = "updatePlayer", at = @At(value = "INVOKE",
            target = "Ljava/util/Set;add(Ljava/lang/Object;)Z"))
    private boolean vanadium$noteSeen(boolean added, @Local(argsOnly = true) ServerPlayer player) {
        InterestMember member = this.vanadium$member();
        if (added && member != null) {
            member.noteSeen(player.connection);
        }
        return added;
    }

    @ModifyExpressionValue(method = "removePlayer", at = @At(value = "INVOKE",
            target = "Ljava/util/Set;remove(Ljava/lang/Object;)Z"))
    private boolean vanadium$noteUnseen(boolean removed, @Local(argsOnly = true) ServerPlayer player) {
        InterestMember member = this.vanadium$member();
        if (removed && member != null) {
            member.noteUnseen(player.connection);
        }
        return removed;
    }

    @WrapMethod(method = "getEffectiveRange")
    private int vanadium$useKnownRange(Operation<Integer> original) {
        InterestMember member = this.vanadium$member();
        return member == null ? original.call() : this.scaledRange(member.range());
    }
}
