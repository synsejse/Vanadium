package com.synsenetwork.vanadium.live;

import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * An entity as the client has it at one moment.
 *
 * @param id   its network ID
 * @param base what the next relative move counts from. As in vanilla's client, a teleport leaves it where it was.
 */
public record KnownEntity(int id, UUID uuid, EntityType<?> type, PositionMoveRotation placement, Vec3 base,
                          boolean onGround) {
    public Vec3 position() {
        return this.placement.position();
    }

    /** The entity at the end of a move, which is where the next one counts from. */
    KnownEntity movedTo(Vec3 position, float yaw, float pitch, boolean onGround) {
        PositionMoveRotation moved = new PositionMoveRotation(position, this.placement.deltaMovement(), yaw, pitch);
        return new KnownEntity(this.id, this.uuid, this.type, moved, position, onGround);
    }

    KnownEntity placedAt(PositionMoveRotation placement, boolean onGround) {
        return new KnownEntity(this.id, this.uuid, this.type, placement, this.base, onGround);
    }
}
