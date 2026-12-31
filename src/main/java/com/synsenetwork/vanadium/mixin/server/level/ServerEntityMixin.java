package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.io.MapFiles;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * <b>Lean updates</b>: the velocity of a mob that walks is not sent, a third of what a crowd's clients received. They
 * move mobs along the positions they get, and use the velocity only of those that swim, fly or fall.
 */
@Mixin(ServerEntity.class)
public abstract class ServerEntityMixin {
    /** Clients show a golem's steps and a bee that sits by their velocity. */
    @Unique
    private static final Set<EntityType<?>> vanadium$VELOCITY_SHOWS = Set.of(EntityTypes.IRON_GOLEM, EntityTypes.BEE);

    /** Above what walking gives a mob, gravity's pull on the ground included. */
    @Unique
    private static final double vanadium$WALKING_SQR = 0.3 * 0.3;

    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    @Final
    private Entity entity;

    @Shadow
    private Vec3 lastSentMovement;

    /** Not asked for a jump, a hit or an explosion: these mark the entity, and are always sent. */
    @ModifyExpressionValue(method = "sendChanges", at = @At(value = "FIELD",
            target = "Lnet/minecraft/server/level/ServerEntity;trackDelta:Z", opcode = Opcodes.GETFIELD))
    private boolean vanadium$sendVelocity(boolean trackDelta) {
        if (!trackDelta || !Vanadium.config().enabled || !Vanadium.config().leanEntityUpdates) {
            return trackDelta;
        }

        // A mob that has just landed is sent once more: clients still have the velocity of its fall.
        boolean walks = this.entity instanceof Mob && this.entity.onGround() && !this.entity.isInWater()
                && this.lastSentMovement.lengthSqr() < vanadium$WALKING_SQR;
        return !walks || vanadium$VELOCITY_SHOWS.contains(this.entity.getType());
    }

    /** The files of a wall of maps would hold up the tracking wave. The frame asks again every ten ticks. */
    @WrapOperation(method = "sendChanges", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/MapItem;getSavedData(Lnet/minecraft/world/level/saveddata/maps/MapId;"
                    + "Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;"))
    private @Nullable MapItemSavedData vanadium$readMapInBackground(@Nullable MapId id, Level level,
                                                                    Operation<MapItemSavedData> original) {
        return Vanadium.config().enabled ? MapFiles.getOrRead(id, this.level) : original.call(id, level);
    }

    /**
     * Vanilla warns. Here it is meant: one that came and went within a tick appears for one
     * ({@code TrackedState.leftTraces}).
     */
    @ModifyExpressionValue(method = "sendPairingData", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;isRemoved()Z"))
    private boolean vanadium$showWhatIsGone(boolean removed) {
        return false;
    }
}
