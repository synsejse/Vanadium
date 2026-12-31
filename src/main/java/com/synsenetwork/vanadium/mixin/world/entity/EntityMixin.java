package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.LoadedChunkCache;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.EntityOwnershipAccess;
import com.synsenetwork.vanadium.concurrent.ForeignWrite;
import com.synsenetwork.vanadium.concurrent.OwnerLocks;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import com.synsenetwork.vanadium.concurrent.PushInbox;
import com.synsenetwork.vanadium.entity.CrowdGrid;
import com.synsenetwork.vanadium.entity.CrowdMemberAccess;
import com.synsenetwork.vanadium.tracking.LocatorBar;
import net.minecraft.core.BlockPos;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.Set;

/**
 * What every entity carries for the entity wave ({@link EntityOwnership}): the lock of its vehicle tree, its inbox of
 * pushes, and scopes around what other ticks change about it. Keeps the cells of crowded sections in step with its box
 * ({@link CrowdGrid}).
 */
@Mixin(Entity.class)
public abstract class EntityMixin implements EntityOwnershipAccess, CrowdMemberAccess {
    @Shadow
    public Optional<BlockPos> mainSupportingBlockPos;

    @Shadow
    public boolean needsSync;

    @Shadow
    private @Nullable Entity vehicle;

    @Unique
    private final OwnerLocks.Lock vanadium$tickLock = new OwnerLocks.Lock();

    @Unique
    private final PushInbox vanadium$pushInbox = new PushInbox();

    @Unique
    private int vanadium$failedTicks;

    @Unique
    private @Nullable Entity vanadium$creator;

    @Unique
    private boolean vanadium$ticking;

    @Unique
    private volatile CrowdGrid.@Nullable Member<?> vanadium$crowdMember;

    @Shadow
    public abstract Level level();

    @Shadow
    public abstract BlockPos blockPosition();

    @Shadow
    public abstract AABB getBoundingBox();

    @Shadow
    public abstract boolean isRemoved();

    @Shadow
    public abstract void push(double x, double y, double z);

    /**
     * Vanilla reads {@code inBlockState} twice, so a concurrent {@code setPosRaw} clearing it on another thread
     * between the two reads makes it return null, and a pushability or climbable check throws.
     */
    @ModifyReturnValue(method = "getInBlockState", at = @At("RETURN"))
    private BlockState vanadium$inBlockStateNeverNull(@Nullable BlockState state) {
        if (state != null) {
            return state;
        }
        return this.level().getBlockState(this.blockPosition());
    }

    /** A chunk that is still loading counts as unloaded here: whoever asks would wait for it next. */
    @WrapMethod(method = "touchingUnloadedChunk")
    private boolean vanadium$touchingUnloadedChunk(Operation<Boolean> original) {
        if (this.level().getChunkSource() instanceof LoadedChunkCache chunks) {
            return !chunks.isLoaded(this.getBoundingBox());
        }
        return original.call();
    }

    /** Vanilla keeps the block it stood on, and the next tick loads that block's chunk to read how slippery it was. */
    @Inject(method = "teleportSetPosition(Lnet/minecraft/world/entity/PositionMoveRotation;"
            + "Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V",
            at = @At("TAIL"))
    private void vanadium$leaveSupportingBlock(PositionMoveRotation from, PositionMoveRotation to,
                                               Set<Relative> relatives, CallbackInfo ci) {
        this.mainSupportingBlockPos = Optional.empty();
    }

    @Override
    public OwnerLocks.Lock vanadium$tickLock() {
        return this.vanadium$tickLock;
    }

    @Override
    public PushInbox vanadium$pushInbox() {
        return this.vanadium$pushInbox;
    }

    @Override
    public int vanadium$failedTicks() {
        return this.vanadium$failedTicks;
    }

    @Override
    public void vanadium$setFailedTicks(int ticks) {
        this.vanadium$failedTicks = ticks;
    }

    @Override
    public @Nullable Entity vanadium$creator() {
        return this.vanadium$creator;
    }

    /** Before the constructor's first write, which would open a scope. */
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;setPos(DDD)V"))
    private void vanadium$rememberCreator(Entity self, double x, double y, double z, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        this.vanadium$creator = vanadium != null ? vanadium.ownership().ticking() : null;
        original.call(self, x, y, z);
    }

    /** Called before anybody can find it in its section. */
    @Inject(method = "setLevelCallback", at = @At("HEAD"))
    private void vanadium$enterLevel(EntityInLevelCallback callback, CallbackInfo ci) {
        this.vanadium$creator = null;
    }

    @Override
    public boolean vanadium$isTicking() {
        return this.vanadium$ticking;
    }

    @Override
    public void vanadium$setTicking(boolean ticking) {
        this.vanadium$ticking = ticking;
    }

    @Override
    public CrowdGrid.@Nullable Member<?> vanadium$crowdMember() {
        return this.vanadium$crowdMember;
    }

    @Override
    public void vanadium$setCrowdMember(CrowdGrid.@Nullable Member<?> member) {
        this.vanadium$crowdMember = member;
    }

    /**
     * Keeps a crowded section's cells in step with this box ({@link CrowdGrid}). Outside crowded sections
     * this is one field read. Inside, a write from another tick waits for this entity's own tick as a position
     * write does, so one entity's box moves never overlap; a box that stays in its cells takes no lock.
     */
    @WrapMethod(method = "setBoundingBox")
    private void vanadium$setBoundingBox(AABB bb, Operation<Void> original) {
        if (this.vanadium$crowdMember == null) {
            original.call(bb);
            return;
        }

        try (OwnershipScope _ = OwnershipScope.enter((Entity) (Object) this, ForeignWrite.POSITION)) {
            this.vanadium$moveInCells(bb, original);
        }
    }

    @Unique
    private void vanadium$moveInCells(AABB bb, Operation<Void> original) {
        CrowdGrid.Member<?> member = this.vanadium$crowdMember;
        if (member == null || !member.beginMove(bb)) {
            original.call(bb);
            return;
        }

        try {
            original.call(bb);
        } finally {
            member.endMove();
        }
    }

    /**
     * A push from another entity's tick goes to this entity's inbox, so crowds never wait on
     * each other and no push is lost to this entity's own movement update running at the same time.
     */
    @WrapMethod(method = "push(DDD)V")
    private void vanadium$push(double x, double y, double z, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
                && vanadium.ownership().deferPush((Entity) (Object) this, x, y, z, true)) {
            return;
        }

        original.call(x, y, z);
    }

    /**
     * The push one body gives another it touches, in every tick they touch. Vanilla has both sent at once, so in a
     * crowd every mob goes to every client 20 times a second instead of at its type's rate (for most, every third
     * tick), which was two thirds of all packets.
     */
    @WrapOperation(method = "push(Lnet/minecraft/world/entity/Entity;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;push(DDD)V"))
    private void vanadium$pushByContact(Entity target, double x, double y, double z, Operation<Void> original) {
        if (!Vanadium.config().enabled || !Vanadium.config().leanEntityUpdates) {
            original.call(target, x, y, z);
            return;
        }

        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.ownership().deferPush(target, x, y, z, false)) {
            ((EntityOwnershipAccess) target).vanadium$pushQuietly(x, y, z);
        }
    }

    @Override
    public void vanadium$pushQuietly(double x, double y, double z) {
        boolean synced = this.needsSync;
        this.push(x, y, z);
        this.needsSync = synced;
    }

    /**
     * What another entity's tick adds, a player to a sulfur cube they walk into, is a push. Clients hear of it as they
     * would.
     */
    @WrapMethod(method = "addDeltaMovement")
    private void vanadium$addDeltaMovement(Vec3 momentum, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && momentum.isFinite()
                && vanadium.ownership()
                        .deferPush((Entity) (Object) this, momentum.x, momentum.y, momentum.z, false)) {
            return;
        }

        original.call(momentum);
    }

    /** Velocity, position and removal of another tick's entity wait for that tick. */
    @WrapMethod(method = "setDeltaMovement(Lnet/minecraft/world/phys/Vec3;)V")
    private void vanadium$setDeltaMovement(Vec3 movement, Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter((Entity) (Object) this, ForeignWrite.VELOCITY)) {
            original.call(movement);
        }
    }

    @WrapMethod(method = "setPosRaw(DDD)V")
    private void vanadium$setPosRaw(double x, double y, double z, Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter((Entity) (Object) this, ForeignWrite.POSITION)) {
            original.call(x, y, z);
        }
    }

    @WrapMethod(method = "setRemoved")
    private void vanadium$setRemoved(Entity.RemovalReason reason, Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter((Entity) (Object) this, ForeignWrite.REMOVE)) {
            original.call(reason);
        }
    }

    /**
     * Damage waits for the target's own tick and is not dealt if that was its last: some targets, such as items, do not
     * look themselves. What calls {@code hurtServer} directly waits in {@link HurtServerMixin}.
     */
    @WrapMethod(method = "hurt")
    private void vanadium$hurt(DamageSource source, float amount, Operation<Void> original) {
        try (OwnershipScope scope = OwnershipScope.enter((Entity) (Object) this, ForeignWrite.HURT)) {
            if (scope == null || !this.isRemoved()) {
                original.call(source, amount);
            }
        }
    }

    @WrapMethod(method = "hurtOrSimulate")
    private boolean vanadium$hurtOrSimulate(DamageSource source, float amount, Operation<Boolean> original) {
        try (OwnershipScope scope = OwnershipScope.enter((Entity) (Object) this, ForeignWrite.HURT)) {
            return (scope == null || !this.isRemoved()) && original.call(source, amount);
        }
    }

    /** Ignition from another entity's tick (flame arrows, fireballs, burning mobs) waits for this entity's tick. */
    @WrapMethod(method = "setRemainingFireTicks")
    private void vanadium$setRemainingFireTicks(int ticks, Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter((Entity) (Object) this, ForeignWrite.OTHER)) {
            original.call(ticks);
        }
    }

    /**
     * What follows the first-tick check only updates the locator bar, which looks for moved players once per tick
     * ({@link LocatorBar}).
     */
    @ModifyExpressionValue(method = "setPosRaw", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;firstTick:Z"))
    private boolean vanadium$skipWaypointUpdates(boolean firstTick) {
        return true;
    }

    /** Vanilla reads each vehicle twice and fails when a rider gets off in between. */
    @Overwrite
    public Entity getRootVehicle() {
        Entity root = (Entity) (Object) this;
        for (Entity above = this.vehicle; above != null; above = above.getVehicle()) {
            root = above;
        }
        return root;
    }

    /** Mounting joins two vehicle trees, so it owns both; one of them is usually the caller's. */
    @WrapMethod(method = "startRiding(Lnet/minecraft/world/entity/Entity;ZZ)Z")
    private boolean vanadium$startRiding(Entity vehicle, boolean force, boolean events, Operation<Boolean> original) {
        try (OwnershipScope _ = OwnershipScope.enterPair((Entity) (Object) this, ForeignWrite.OTHER);
                OwnershipScope _ = OwnershipScope.enterPair(vehicle, ForeignWrite.OTHER)) {
            return original.call(vehicle, force, events);
        } finally {
            vanadium$followVehicle();
        }
    }

    /** Rewrites the vehicle's list of passengers, which someone else may be getting off as well. */
    @WrapMethod(method = "removeVehicle")
    private void vanadium$removeVehicle(Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter((Entity) (Object) this, ForeignWrite.OTHER)) {
            original.call();
        } finally {
            vanadium$followVehicle();
        }
    }

    @Unique
    private static void vanadium$followVehicle() {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.ownership().followVehicle();
        }
    }
}
