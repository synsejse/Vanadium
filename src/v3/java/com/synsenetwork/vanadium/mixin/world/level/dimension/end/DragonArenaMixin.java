package com.synsenetwork.vanadium.mixin.world.level.dimension.end;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.travel.DragonArena;
import com.synsenetwork.vanadium.travel.DragonArenaAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.UUID;

/**
 * Lets a dragon fight read its arena only once all of it is loaded. Vanilla waits for the missing chunks in the tick,
 * or in the packet of the player who places an end crystal. When the dragon dies it also takes the height of a missing
 * chunk for the bottom of the level, and builds the exit portal there.
 */
@Mixin(EnderDragonFight.class)
public abstract class DragonArenaMixin implements DragonArenaAccess {
    @Shadow
    private boolean skipArenaLoadedCheck;

    @Shadow
    private @Nullable UUID dragonUUID;

    @Shadow
    private @Nullable BlockPos exitPortalLocation;

    /** Null until the fight has its level. */
    @Unique
    private @Nullable DragonArena vanadium$arena;

    @Shadow
    public abstract void tryRespawn();

    @Override
    public @Nullable DragonArena vanadium$arena() {
        return this.vanadium$arena;
    }

    @Inject(method = "init", at = @At("RETURN"))
    private void vanadium$createArena(ServerLevel level, long seed, BlockPos origin, CallbackInfo ci) {
        this.vanadium$arena = DragonArena.of(level, origin, this.exitPortalLocation);
    }

    /** In vanilla the bar goes with the dragon. */
    @ModifyArg(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerBossEvent;setVisible(Z)V"))
    private boolean vanadium$hideDeadDragon(boolean visible) {
        return visible && (this.vanadium$arena == null || !this.vanadium$arena.isEnding());
    }

    /** In vanilla a death and the crystals have their effect at once, whether or not a player is near the fight. */
    @ModifyExpressionValue(method = "tick", at = @At(value = "INVOKE", target = "Ljava/util/Collection;isEmpty()Z"))
    private boolean vanadium$isArenaUnused(boolean withoutPlayers) {
        return withoutPlayers && (this.vanadium$arena == null
                || !this.vanadium$arena.isRespawnRequested() && !this.vanadium$arena.isEnding());
    }

    @Inject(method = "tick", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/server/level/ServerChunkCache;addTicketWithRadius("
                    + "Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)V"))
    private void vanadium$holdArena(CallbackInfo ci) {
        if (this.vanadium$arena != null) {
            this.vanadium$arena.hold();
        }
    }

    @Inject(method = "tick", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/server/level/ServerChunkCache;removeTicketWithRadius("
                    + "Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)V"))
    private void vanadium$releaseArena(CallbackInfo ci) {
        if (this.vanadium$arena != null) {
            this.vanadium$arena.release();
        }
    }

    @WrapMethod(method = "isArenaLoaded")
    private boolean vanadium$isWholeArenaLoaded(Operation<Boolean> original) {
        if (this.skipArenaLoadedCheck || this.vanadium$arena == null) {
            return original.call();
        }
        return this.vanadium$arena.isReady();
    }

    /** Only the dragon of this fight needs the arena. Vanilla compares them again when the arena is there. */
    @WrapMethod(method = "setDragonKilled")
    private void vanadium$endFight(EnderDragon dragon, Operation<Void> original) {
        if (this.skipArenaLoadedCheck || this.vanadium$arena == null || !dragon.getUUID().equals(this.dragonUUID)) {
            original.call(dragon);
            return;
        }
        this.vanadium$arena.end(() -> original.call(dragon));
    }

    /** A crystal can be destroyed while nobody is near the fight. */
    @WrapMethod(method = "abortRespawnSequence")
    private void vanadium$endRespawn(Operation<Void> original) {
        if (this.skipArenaLoadedCheck || this.vanadium$arena == null) {
            original.call();
            return;
        }
        this.vanadium$arena.end(() -> original.call());
    }

    /** With the arena loaded, and before the scan, which looks for the portal and for a living dragon. */
    @Inject(method = "tick", at = @At(value = "FIELD", opcode = Opcodes.GETFIELD, ordinal = 0,
            target = "Lnet/minecraft/world/level/dimension/end/EnderDragonFight;needsStateScanning:Z"))
    private void vanadium$finishEnding(CallbackInfo ci) {
        if (this.vanadium$arena != null) {
            this.vanadium$arena.finishEnding();
        }
    }

    /** With the arena loaded and scanned, and before the stage is read, so that the respawn begins in this tick. */
    @Inject(method = "tick", at = @At(value = "FIELD", opcode = Opcodes.GETFIELD, ordinal = 0,
            target = "Lnet/minecraft/world/level/dimension/end/EnderDragonFight;respawnStage:"
                    + "Lnet/minecraft/world/level/dimension/end/DragonRespawnStage;"))
    private void vanadium$resumeRespawn(CallbackInfo ci) {
        if (this.vanadium$arena != null && this.vanadium$arena.takeRespawnRequest()) {
            // From the start, because the crystals can be gone.
            this.tryRespawn();
        }
    }

    /** In vanilla the dragon is dead already, or the last respawn over, and the crystals can begin one. */
    @Inject(method = "tryRespawn", cancellable = true, at = @At("HEAD"))
    private void vanadium$holdUntilEnded(CallbackInfo ci) {
        if (this.vanadium$arena != null && this.vanadium$arena.isEnding()) {
            this.vanadium$arena.requestRespawn();
            ci.cancel();
        }
    }

    /** The fight doesn't know where its portal is. */
    @Inject(method = "tryRespawn", cancellable = true, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/dimension/end/EnderDragonFight;findExitPortal()"
                    + "Lnet/minecraft/world/level/block/state/pattern/BlockPattern$BlockPatternMatch;"))
    private void vanadium$holdPortalSearch(CallbackInfo ci) {
        this.vanadium$awaitArena(ci);
    }

    /** All crystals are there, and the portals between them are to be removed. */
    @Inject(method = "respawnDragon", cancellable = true, at = @At("HEAD"))
    private void vanadium$holdRespawn(List<EndCrystal> crystals, CallbackInfo ci) {
        this.vanadium$awaitArena(ci);
    }

    @Unique
    private void vanadium$awaitArena(CallbackInfo ci) {
        if (this.skipArenaLoadedCheck || this.vanadium$arena == null || this.vanadium$arena.isReady()) {
            return;
        }
        this.vanadium$arena.requestRespawn();
        ci.cancel();
    }
}
